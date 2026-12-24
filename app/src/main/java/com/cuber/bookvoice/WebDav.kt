package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import android.util.Xml
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit
import androidx.core.content.edit
import androidx.core.net.toUri

/**
 * Свой сервер как третье место синхронизации (24.12.2026, просьба Сержа: «чувак
 * хочет себе сделать сервер, не облако»).
 *
 * ПОЧЕМУ WEBDAV, А НЕ «КЛИЕНТ ПОД NEXTCLOUD». NextCloud, ownCloud, rclone, dufs,
 * Baikal, Яндекс.Диск через `webdav.yandex.ru` и шары на роутере говорят по одному
 * и тому же открытому протоколу — WebDAV (RFC 4918) поверх обычного HTTP. Это
 * родной протокол NextCloud: его собственный клиент для Windows ходит именно так.
 * Значит один транспорт закрывает и чужой сервер «у чувака», и его же NextCloud —
 * достаточно поменять адрес. Специфические API (ocs у NextCloud, REST у Яндекса)
 * не трогаем нарочно: они у каждого свои, и поддерживать их — значит гоняться за
 * версиями чужих серверов.
 *
 * ЧТО МЫ УМЕЕМ ИЗ WEBDAV, И ЧЕГО НЕ НУЖНО. Нужно шесть команд: PROPFIND (что
 * лежит в папке), GET, PUT, MKCOL (завести папку), MOVE (убрать книгу в корзину)
 * и DELETE (запасной путь, если сервер не умеет MOVE). Блокировки (LOCK),
 * поиск и свойства мы не трогаем: синхронизацией владеет одно приложение за раз,
 * а чужие редакторы в нашей папке не живут.
 *
 * ГДЕ ЛЕЖИТ. Человек вводит адрес ПАПКИ, в которой мы работаем (у NextCloud это
 * обычно `https://сервер/remote.php/dav/files/логин/BookVoice`), и сам решает,
 * создавать её или предоставить как есть: при первой записи мы заводим её сами.
 * Внутри — те же два яруса, что у Яндекса: файлы синхронизации лежат в корне этой
 * папки (по одному на установку, см. SyncStore 08.12.2026), книги в `books/`,
 * убранное в `trash/`. Имена подпапок ASCII, а не «BookVoice — удалённое»: чужой
 * сервер может лежать на файловой системе без кириллицы в именах, а смысл строки
 * человеку говорит журнал, а не имя папки.
 *
 * ПРО ПАРОЛЬ, ОТДЕЛЬНО. Он живёт в файле настроек «auth» — том же, что исключён
 * из системного облачного бэкапа (см. [AuthStore]), и НИКОГДА не попадает в
 * diag.log: ни сам, ни его начало, ни длина. В журнал идут адрес (без логина) и
 * причина отказа сервера. Поля ввода в настройках — одно секретное, с явным
 * переключателем «показать», чтобы человек мог перечитать набранное диктором.
 *
 * ПРО «http без s». Разрешаем: локальная сеть у человека своя, и самодельный
 * сервер без сертификата — норма. Но предупреждаем словами, что пароль пойдёт
 * открытым текстом, и пишем это же в журнал (сам пароль — нет).
 */
object WebDav {

    private const val KEY_URL = "webdav_url"
    private const val KEY_USER = "webdav_user"
    private const val KEY_PASS = "webdav_pass"

    /** Подпапки внутри выбранной папки. */
    private const val BOOKS = "books"
    private const val TRASH = "trash"

    /** Цифры для процентного кодирования — заглавными, как требует стандарт. */
    private val HEX = "0123456789ABCDEF".toCharArray()

    private val JSON = "application/json".toMediaType()
    private val OCTET = "application/octet-stream".toMediaType()
    private val XML_BODY = "application/xml; charset=utf-8".toMediaType()

    /**
     * Список свойств, которые просим у сервера. Просим конкретные, а не `allprop`:
     * someprop обязателен по стандарту, его понимают все, а allprop на некоторых
     * серверах вываливает по десятку свойств на файл — лишние байты там, где мы и
     * так знаем три нужных (тип, размер, имя).
     */
    private const val PROPFIND_BODY =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
            "<d:resourcetype/><d:getcontentlength/><d:displayname/>" +
            "</d:prop></d:propfind>"

    /** Загрузку книги в сотни мегабайт не гоняем по чужим таймаутам: 60 секунд на
     *  чтение и на запись — это пауза между пакетами, а не на весь файл. */
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // Перенаправление на свой адрес разворачиваем сами: okhttp умеет
            // переспрашивать только GET и HEAD, а нам так же нужны PROPFIND, PUT
            // и MOVE (NextCloud на устаревший путь `/remote.php/webdav/` отвечает
            // именно перенаправлением).
            .followRedirects(false)
            .build()
    }

    /** Пароли и адреса — в «auth», вне системного бэкапа (см. [AuthStore]). */
    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("auth", Context.MODE_PRIVATE)

    /** Ответ сервера: код, текст тела (для XML и для причин отказа), причина для
     *  человека и — если сервер переставил нас на другой адрес — новый адрес папки. */
    private class Out(
        val code: Int,
        val text: String = "",
        val error: String? = null,
        val base: String = "",
    )

    /** Файл на сервере: имя и размер (0 — сервер размер не отдал). */
    class Entry(val name: String, val size: Long)

    /** Содержимое папки. Пустой список — «папка пуста», это не ошибка. */
    data class Items(val list: List<Entry> = emptyList(), val error: String? = null)

    /** Файл синхронизации: тело (null — файла нет) или причина отказа. */
    class Text(val body: String? = null, val error: String? = null)

    // ---------------- Что хранится и как это приводится к виду ----------------

    fun url(c: Context): String? = raw(c, KEY_URL)
    fun user(c: Context): String? = raw(c, KEY_USER)

    /** Есть ли сохранённый пароль — нужно для поля ввода: пустое поле значит
     *  «оставить прежний», а не «стирать». */
    fun hasPass(c: Context): Boolean = !raw(c, KEY_PASS).isNullOrBlank()

    /** Сам сохранённый пароль. Зовётся ОДИН раз — кнопкой «Показать сохранённый
     *  пароль», после подтверждения владельца телефона. Наружу (в журнал, в строку
     *  на экране, в диалог) это значение не отдаётся ни целиком, ни частями. */
    fun pass(c: Context): String? = raw(c, KEY_PASS)

    private fun raw(c: Context, key: String): String? =
        prefs(c).getString(key, null)?.takeIf { it.isNotBlank() }

    /** Сервер задан: адрес есть — считать, что место подключено. Логин не обязателен:
     *  свои шары часто отдают файлы без всякого входа. */
    fun connected(c: Context): Boolean = !url(c).isNullOrBlank()

    /**
     * Сохраняем настройки. [pass] — null означает «пароль не трогать» (пустое поле
     * в окне человек может оставить нарочно, стирая только адрес).
     */
    fun save(c: Context, url: String, login: String, pass: String?) {
        val root = normalize(url)
        prefs(c).edit {
            putString(KEY_URL, root)
            putString(KEY_USER, login.trim())
            if (pass != null) putString(KEY_PASS, pass)
        }
        // В журнале — только адрес без логина и без пароля: человек не должен из
        // присланного diag.log узнавать, что где-то лежит его пароль.
        Diag.log(c, "webdav", "сервер сохранён: ${brief(root)}${if (login.isBlank()) "" else ", вход задан"}")
        if (root.startsWith("http://")) {
            Diag.log(c, "webdav", "адрес без https: пароль пойдёт открытым текстом")
        }
    }

    /** Забыть сервер целиком, вместе с паролем. */
    fun reset(c: Context) {
        val had = connected(c)
        prefs(c).edit {
            remove(KEY_URL)
            remove(KEY_USER)
            remove(KEY_PASS)
        }
        if (had) Diag.log(c, "webdav", "сервер забыт, пароль удалён с телефона")
    }

    /**
     * То, что вставил человек, превращаем в рабочий адрес папки: убираем пробелы и
     * косую черту на конце (иначе у нас появится пустой сегмент пути), а если
     * человек не написал протокол — домысливаем https, а не http: сама опечатка
     * «забыл s» не должна уводить пароль в открытый текст.
     */
    fun normalize(input: String): String {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        return s
    }

    /** Адрес для строки на экране и для журнала: хост и последняя папка. Полную
     *  строку показывать смысла нет — у NextCloud она длинная и диктор тратит на
     *  неё пол-экрана, а различается человек по имени папки. */
    fun brief(full: String): String = runCatching {
        val u = full.toUri()
        val host = u.host ?: return@runCatching full
        val tail = u.pathSegments.lastOrNull { it.isNotBlank() }
        if (tail.isNullOrBlank()) host else "$host/$tail"
    }.getOrDefault(full)

    /**
     * Путь внутри выбранной папки в виде, пригодном для адреса: каждый сегмент по
     * частям, лишние точки и пустые сегменты долой. internal ради теста — именно
     * здесь имя книги превращается в адрес, и ошибись мы на одном символе, книга
     * уедет под другим именем.
     */
    internal fun encoded(rel: String): String =
        rel.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/") { escape(it) }

    /**
     * Процентное кодирование по RFC 3986: без изменений остаются только латинские
     * буквы, цифры и четыре знака («-», «.», «_», «~»), всё прочее — байты UTF-8 в
     * шестнадцатеричном виде.
     *
     * Почему сами, а не `Uri.encode`: штатный кодировщик считает безобидными
     * «&», «=», «+», «;» и «@», а серверы трактуют их по-разному — у Apache и
     * самописных шар «имя+точка.txt» на входе превращается в «имя точка.txt» на
     * выходе, и книга живёт под двумя именами. Полный список безопасного стоит
     * держать узким нарочно.
     */
    internal fun escape(part: String): String = buildString {
        for (b in part.toByteArray()) {
            val v = b.toInt() and 0xFF
            val ch = v.toChar()
            val safe = ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~'
            if (safe) {
                append(ch)
            } else {
                append('%')
                append(HEX[(v shr 4) and 0xF])
                append(HEX[v and 0xF])
            }
        }
    }

    /** Полный адрес файла или папки внутри выбранной. */
    private fun link(base: String, rel: String): String {
        val path = encoded(rel)
        return if (path.isEmpty()) base else "$base/$path"
    }

    /** Заголовок входа, если имя задано. Basic — единственный способ, который
     *  есть везде: NextCloud, ownCloud, rclone, Apache, IIS. Отдаём его сразу,
     *  не дожидаясь ответа 401: лишний круг туда-сюда на мобильной сети — это
     *  секунды, а серверы принимают упреждающий вход без разговоров. */
    private fun authHeader(c: Context): String? {
        val login = user(c) ?: return null
        val pass = raw(c, KEY_PASS).orEmpty()
        val pair = "$login:$pass".toByteArray()
        return "Basic " + Base64.encodeToString(pair, Base64.NO_WRAP)
    }

    // ---------------- Транспорт ----------------

    /**
     * Один запрос. [rel] — путь внутри выбранной папки («», «books»,
     * «books/имя.txt»). Тело читаем в строку только здесь: списки PROPFIND и файлы
     * синхронизации маленькие, а книги ходят отдельными потоковыми функциями.
     */
    private fun send(
        c: Context,
        method: String,
        rel: String,
        depth: String? = null,
        dest: String? = null,
        overwrite: Boolean = false,
        body: RequestBody? = null,
    ): Out {
        var base = url(c) ?: return Out(0, error = c.getString(R.string.webdav_need_url))
        var hops = 0
        while (true) {
            val builder = Request.Builder().url(link(base, rel))
            authHeader(c)?.let { builder.header("Authorization", it) }
            depth?.let { builder.header("Depth", it) }
            dest?.let { builder.header("Destination", it) }
            if (overwrite) builder.header("Overwrite", "T")
            builder.method(method, body)
            try {
                client.newCall(builder.build()).execute().use { resp ->
                    val code = resp.code
                    val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    val loc = resp.header("Location")
                    if (code in 300..399 && !loc.isNullOrBlank() && hops < 3) {
                        val next = rebase(base, loc, rel)
                        if (next != null) {
                            hops++
                            base = next
                            return@use
                        }
                    }
                    return Out(code, text, base = base)
                }
            } catch (e: IOException) {
                return Out(0, error = c.getString(R.string.webdav_unreachable, reason(e)))
            } catch (e: IllegalArgumentException) {
                // Сюда приходят адреса, которые не разбираются как URL: человек
                // вставил «nextcloud.local/» с пробелом или вообще слово.
                return Out(0, error = c.getString(R.string.webdav_bad_url))
            }
        }
    }

    /** Сервер сказал «переезжай» — восстанавливаем адрес папки из нового пути.
     *  internal ради теста: перенаправление — единственное место, где мы разбираем
     *  чужой адрес руками, и проверить его без живого сервера можно только так. */
    internal fun rebase(base: String, loc: String, rel: String): String? {
        val u = base.toHttpUrlOrNull() ?: return null
        val to = u.resolve(loc) ?: return null
        var s = to.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
        val tail = "/${link("", rel).trim('/')}"
        if (rel.isNotEmpty() && s.endsWith(tail)) s = s.dropLast(tail.length)
        return s.ifBlank { null }
    }

    /** Человеческая причина: что сказал сервер (текст отказа) или почему он не
     *  ответил. Парола здесь быть не может — сервер его не отдаёт, а мы не пишем. */
    private fun fail(c: Context, out: Out, want: String): String = when {
        out.error != null -> out.error
        out.code == 401 || out.code == 403 -> c.getString(R.string.webdav_denied)
        out.code == 404 -> c.getString(R.string.webdav_not_found, brief(out.base))
        out.code == 405 || out.code == 501 -> c.getString(R.string.webdav_no_write, want)
        out.code == 507 -> c.getString(R.string.webdav_full)
        else -> c.getString(R.string.webdav_err, serverReason(out.text, out.code))
    }

    /** Из тела отказа — первая внятная строка. NextCloud и ownCloud кладут
     *  причину в XML, rclone и dufs — в голый текст; и там, и там вытаскиваем
     *  читаемое, не больше пары строк. */
    private fun serverReason(text: String, code: Int): String {
        val t = text.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
        return if (t.isBlank()) "HTTP $code" else "HTTP $code, $t".take(180)
    }

    private fun reason(e: Exception): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    // ---------------- Папки и файлы ----------------

    /** Что лежит в папке [rel] — только файлы, папки пропускаем: у нас два яруса,
     *  и глубже мы не ходим (Depth 1 намеренно, рекурсивный обход сервера дорог). */
    private fun list(c: Context, rel: String): Items {
        val out = send(c, "PROPFIND", rel, depth = "1", body = PROPFIND_BODY.toRequestBody(XML_BODY))
        when {
            out.error != null -> return Items(error = out.error)
            out.code == 207 -> return Items(list = parseListing(out.text))
            // Папки ещё нет — это первый прогон, а не беда: содержимое пустое.
            out.code == 404 || out.code == 409 -> return Items()
            out.code == 405 || out.code == 501 -> return Items(
                error = c.getString(R.string.webdav_no_propfind, brief(out.base))
            )
            out.code == 401 || out.code == 403 -> return Items(
                error = c.getString(R.string.webdav_denied)
            )
            else -> return Items(error = c.getString(R.string.webdav_err, serverReason(out.text, out.code)))
        }
    }

    /**
     * Разбор ответа PROPFIND. Работаем через штатный XmlPullParser: у нас в
     * проекте нет ни Moshi, ни JAXB, а тащить библиотеку ради трёх тегов незачем.
     * Префиксы пространств имён («D:», «d:», «nc:») у серверов разные, поэтому
     * сравниваем локальное имя, сняв префикс — так же делают клиенты на curl.
     */
    private fun parseListing(xml: String): List<Entry> {
        val out = ArrayList<Entry>()
        val parser = Xml.newPullParser()
        // Если реализация не поддерживает обработку пространств имён, не беда:
        // имена мы всё равно читаем без префикса.
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) }
        runCatching { parser.setInput(StringReader(xml)) }
        var inResponse = false
        var href = ""
        var shown = ""
        var size = 0L
        var dir = false
        while (true) {
            val ev = runCatching { parser.next() }.getOrDefault(XmlPullParser.END_DOCUMENT)
            if (ev == XmlPullParser.END_DOCUMENT) break
            if (ev == XmlPullParser.START_TAG) {
                when (localName(parser.name)) {
                    "response" -> {
                        inResponse = true; href = ""; shown = ""; size = 0L; dir = false
                    }
                    // nextText() сам доходит до закрывающего тега, поэтому его
                    // вызов здесь — и чтение, и продвижение разбора.
                    "href" -> if (inResponse) href = runCatching { parser.nextText() }.getOrDefault("")
                    "displayname" -> if (inResponse) shown = runCatching { parser.nextText() }.getOrDefault("")
                    "getcontentlength" ->
                        if (inResponse) size = runCatching { parser.nextText().trim().toLongOrNull() }.getOrNull() ?: 0L
                    "collection" -> if (inResponse) dir = true
                }
            } else if (ev == XmlPullParser.END_TAG && localName(parser.name) == "response") {
                inResponse = false
                val name = entryName(href, shown)
                if (name != null && !dir) out.add(Entry(name, size))
            }
        }
        return out
    }

    /** Имя файла по ответу сервера. Берём из href (он обязан быть адресом файла),
     *  `displayname` — только запасной путь: у некоторых серверов он пустой, а у
     *  NextCloud в нём имя без кодирования, что как раз и удобно. */
    private fun entryName(href: String, shown: String): String? {
        val last = href.trim().trimEnd('/').substringAfterLast('/')
        val fromHref = if (last.isBlank()) "" else runCatching { Uri.decode(last) }.getOrDefault(last)
        val n = fromHref.ifBlank { shown.trim() }
        if (n.isBlank() || n == "." || n == ".." || n.contains('/')) return null
        return n
    }

    /** Локальное имя тега без префикса пространства имён. */
    private fun localName(name: String?): String = name?.substringAfterLast(':').orEmpty()

    /** Прочитать файл по имени. Нет файла — пустой ответ без ошибки: для файла
     *  синхронизации это первый прогон. */
    fun read(c: Context, name: String): Text {
        val out = send(c, "GET", name)
        return when {
            out.error != null -> Text(error = out.error)
            out.code == 404 -> Text()
            out.code in 200..299 -> Text(body = out.text)
            out.code == 401 || out.code == 403 -> Text(error = c.getString(R.string.webdav_denied))
            else -> Text(error = c.getString(R.string.webdav_err, serverReason(out.text, out.code)))
        }
    }

    /** Записать файл целиком (PUT). null — получилось. */
    fun write(c: Context, name: String, body: String): String? {
        val out = send(c, "PUT", name, body = body.toRequestBody(JSON))
        return if (out.code in 200..299) null else fail(c, out, "запись")
    }

    /** Завести папку. Уже существующая папка — не ошибка: серверы отвечают на
     *  повторный MKCOL то 405 (Method Not Allowed), то 423 (Locked), а на
     *  отсутствующую родительскую папку — 409 (Conflict). */
    private fun mkdir(c: Context, rel: String): String? {
        val out = send(c, "MKCOL", rel)
        return when {
            out.error != null -> out.error
            out.code in 200..299 -> null
            out.code == 405 || out.code == 409 || out.code == 423 || out.code == 301 ->
                if (exists(c, rel)) null else out.let { fail(c, it, "создание папки") }
            out.code == 401 || out.code == 403 -> c.getString(R.string.webdav_denied)
            else -> fail(c, out, "создание папки")
        }
    }

    /** Есть ли на сервере папка [rel] (Depth 0 — один ответ про сам объект). */
    private fun exists(c: Context, rel: String): Boolean {
        val out = send(c, "PROPFIND", rel, depth = "0", body = PROPFIND_BODY.toRequestBody(XML_BODY))
        return out.error == null && out.code == 207
    }

    /** Все места, где мы на сервере живём: сама папка, книги и корзина. */
    private fun ensureDirs(c: Context): String? {
        if (!exists(c, "")) mkdir(c, "")?.let { return it }
        mkdir(c, BOOKS)?.let { return it }
        return mkdir(c, TRASH)
    }

    /**
     * Кнопка «проверить доступ»: один заход, который отвечает на все вопросы сразу.
     * null — сервер отвечает и писать умеет; иначе причина словами. Пустую папку
     * заводим здесь же: человек жмёт «проверить» именно тогда, когда её ещё нет.
     */
    fun check(c: Context): String? {
        if (!connected(c)) return c.getString(R.string.webdav_need_url)
        val probe = send(c, "PROPFIND", "", depth = "0", body = PROPFIND_BODY.toRequestBody(XML_BODY))
        when {
            probe.error != null -> return probe.error
            probe.code == 207 -> Unit
            probe.code == 404 || probe.code == 409 -> {
                val mk = mkdir(c, "")
                if (mk != null) return mk
                Diag.log(c, "webdav", "папки на сервере не было — создал")
            }
            probe.code == 401 || probe.code == 403 -> return c.getString(R.string.webdav_denied)
            probe.code == 405 || probe.code == 501 ->
                return nextcloudHint(c) ?: c.getString(R.string.webdav_no_propfind, brief(probe.base))
            else -> return c.getString(R.string.webdav_err, serverReason(probe.text, probe.code))
        }
        return ensureDirs(c)
    }

    /**
     * Адрес оказался корнем сайта, а не папкой WebDAV (главная страница отвечает
     * 405 на PROPFIND). Самый частый случай такого в жизни — NextCloud: у него
     * ШАРЫ висит на /remote.php/dav/files/<логин>/, а человек вписывает просто
     * адрес сервера. [davSuggest] узнаёт сервер по его же визитке status.php и
     * возвращает точный адрес; интерфейс показывает его словами и может подставить
     * одним нажатием. Сам молча переписать адрес нельзя: логин входа и имя папки
     * вещей не заменяют, и угаданный путь значит потом писать не туда — решает
     * человек.
     */
    private fun nextcloudHint(c: Context): String? =
        davSuggest(c)?.let { c.getString(R.string.webdav_nextcloud, it) }

    /** Кэш догадки: статуску тянем один раз на адрес, а не на каждый показ окна. */
    @Volatile
    private var suggestedFor: String? = null

    @Volatile
    private var suggestedUrl: String? = null

    /** Кнопка «Подставить адрес»: вписывает догадку сам, имя входа и пароль не
     *  трогает. После этого check() с новым адресом отвечает уже по делу. */
    fun applySuggestion(c: Context): Boolean {
        val fix = davSuggest(c) ?: return false
        save(c, fix, user(c).orEmpty(), null)
        Diag.log(c, "webdav", "адрес подправлен подсказкой, вход и пароль не тронуты")
        return true
    }

    /** Точный DAV-адрес, если сервер на вписанном адресе — NextCloud, иначе null.
     *  Результат запоминается до смены адреса: диалог отказа и повторная проверка
     *  зовут это подряд, дёргать сервер второй раз незачем. */
    fun davSuggest(c: Context): String? {
        val base = url(c) ?: return null
        if (suggestedFor == base) return suggestedUrl
        val root = runCatching {
            base.toHttpUrlOrNull()?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null)?.build()
        }.getOrNull()
        if (root == null) {
            suggestedFor = base
            suggestedUrl = null
            return null
        }
        val isNextcloud = runCatching {
            val req = Request.Builder()
                .url(root.newBuilder().addPathSegment("status.php").build())
                .header("User-Agent", "BookVoice")
                .build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use false
                JSONObject(r.body?.string().orEmpty()).optString("productname") == "Nextcloud"
            }
        }.getOrDefault(false)
        val name = user(c)?.takeIf { it.isNotBlank() } ?: "<логин>"
        val dav = if (isNextcloud) runCatching {
            root.newBuilder().addPathSegment("remote.php").addPathSegment("dav")
                .addPathSegment("files").addPathSegment(name).build().toString()
        }.getOrNull() else null
        suggestedFor = base
        suggestedUrl = dav
        if (dav != null) Diag.log(c, "webdav", "корень сайта — это Nextcloud; вебдав ждёт адрес $dav")
        return dav
    }

    // ---------------- То, чего ждёт интерфейс Cloud из SyncStore ----------------

    /** Файлы синхронизации в корне папки. */
    fun listSync(c: Context): Items =
        list(c, "").let { it.copy(list = it.list.filter { e -> SyncStore.isSyncDoc(e.name) }) }

    /** Что лежит в папке книг. */
    fun listBooks(c: Context): Items = list(c, BOOKS)

    fun ensureBooks(c: Context): String? = mkdir(c, BOOKS)

    fun ensureTrash(c: Context): String? = mkdir(c, TRASH)

    /** Старый единый файл — тот же путь, что и у Яндекса, только в нашей папке. */
    fun readLegacy(c: Context): Text = read(c, SyncStore.FILE_NAME)

    fun writeLegacy(c: Context, body: String): String? = write(c, SyncStore.FILE_NAME, body)

    /** Залить книгу потоком: целиком в память её брать нельзя, она бывает и в
     *  сотни мегабайт. */
    fun uploadBook(c: Context, name: String, src: File): String? {
        val out = send(c, "PUT", "$BOOKS/$name", body = src.asRequestBody(OCTET))
        return if (out.code in 200..299) null else fail(c, out, "загрузку")
    }

    /** Скачать книгу в файл, тоже потоком. Недокачанный файл убираем: огрызок на
     *  полке неотличим от целого, а открывается битым. */
    fun downloadBook(c: Context, name: String, dest: File): String? {
        val builder = Request.Builder().url(link(url(c).orEmpty(), "$BOOKS/$name"))
        authHeader(c)?.let { builder.header("Authorization", it) }
        var base = url(c) ?: return c.getString(R.string.webdav_need_url)
        var hops = 0
        while (true) {
            try {
                client.newCall(builder.url(link(base, "$BOOKS/$name")).build()).execute().use { resp ->
                    val code = resp.code
                    if (code in 300..399 && hops < 3) {
                        val loc = resp.header("Location")
                        val next = loc?.let { rebase(base, it, "$BOOKS/$name") }
                        if (next != null) { hops++; base = next; return@use }
                    }
                    if (code !in 200..299) {
                        val t = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                        return if (code == 401 || code == 403) c.getString(R.string.webdav_denied)
                        else c.getString(R.string.webdav_err, serverReason(t, code))
                    }
                    val body = resp.body ?: return c.getString(R.string.webdav_err, "пустой ответ")
                    dest.outputStream().use { out -> body.byteStream().copyTo(out) }
                    return null
                }
            } catch (e: IOException) {
                runCatching { dest.delete() }
                return c.getString(R.string.webdav_unreachable, reason(e))
            } catch (e: IllegalArgumentException) {
                runCatching { dest.delete() }
                return c.getString(R.string.webdav_bad_url)
            }
        }
    }

    /**
     * Убрать книгу с глаз: переносим в `trash/`, не стираем — владелец всегда
     * может достать её с сервера руками.
     *
     * Заголовок Destination отдаём ПОЛНЫМ адресом: так требует стандарт, и так
     * понимают NextCloud и Apache. Часть самописных серверов принимает и путь от
     * корня, но полагаться на это незачем.
     *
     * Почему тут запасной путь, а у Яндекса его нет: MOVE держат не все. Сервер,
     * у которого только перемещение не задался, всё равно умеет COPY и DELETE, а
     * человеку важен результат — книга уехала из папки. 403 на несуществующий
     * источник отвечает rclone (NextCloud отвечает 404), поэтому и пропущен сюда:
     * проверяем после, остался ли файл на месте.
     */
    fun moveToTrash(c: Context, name: String): String? {
        val base = url(c) ?: return c.getString(R.string.webdav_need_url)
        val from = "$BOOKS/$name"
        val to = "$TRASH/$name"
        val out = send(c, "MOVE", from, dest = link(base, to), overwrite = true)
        if (out.code in 200..299) return null
        if (!exists(c, from)) {
            // Файла в папке книг больше нет: либо перенос всё-таки удался, либо его
            // убрало второе устройство раньше. Итог тот же — ошибки нет.
            Diag.log(c, "webdav", "перенос ответил HTTP ${out.code}, но книги в папке уже нет — считаю убранной")
            return null
        }
        Diag.log(c, "webdav", "перенос не принят (HTTP ${out.code}), пробую копированием")
        val cp = send(c, "COPY", from, dest = link(base, to), overwrite = true)
        if (cp.code !in 200..299) return fail(c, cp, "перенос")
        val del = send(c, "DELETE", from)
        // Копия легла, а оригинал не убрался: оставляем обе, хуже от этого не
        // станет — при следующем прогоне план увидит ту же длину и не станет
        // лить заново, а удаление книги попробуем ещё раз.
        if (del.code !in 200..299) {
            Diag.log(c, "webdav", "копия легла, а оригинал не убрался: HTTP ${del.code}")
        }
        return null
    }

    /** Список для экрана: адрес, вход и есть ли пароль. Никаких секретов. */
    fun describe(c: Context): String {
        val u = url(c) ?: return c.getString(R.string.webdav_none)
        val login = user(c)
        return brief(u) + if (login.isNullOrBlank()) "" else " (" + login + ")"
    }
}
