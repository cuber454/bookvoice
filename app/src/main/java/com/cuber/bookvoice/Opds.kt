package com.cuber.bookvoice

import android.content.Context
import android.text.Html
import android.util.Xml
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Онлайн-каталоги книг в формате OPDS (v0.3.20).
 *
 * Каталог — это лента Atom: внутри «папки» (записи со ссылкой на другую
 * OPDS-ленту — type application/atom+xml) и «книги» (записи со ссылкой
 * acquisition на файл — type application/epub+zip и т.п.). Книгу качаем
 * файлом в filesDir и добавляем в библиотеку как обычную запись.
 *
 * Какие источники хранятся — [OpdsPrefs]; скачивание/парсинг — [OpdsNet] и
 * [OpdsParser]; экран — [CatalogActivity].
 */
open class OpdsException(
    message: String,
    /** Вид неудачи — по нему выбирается фраза для владельца. [message] при этом
     *  остаётся техническим («сервер ответил: HTTP 503») и уходит в журнал. */
    val fail: NetFail? = null,
) : Exception(message)

/** Скачивание отменил владелец (0.4.83, msg7004). Не поломка: служба
 *  скачивания по этому исключению просто убирает уведомление и молчит. */
class DownloadCancelled : Exception("скачивание отменено")

/** Виды сетевой неудачи, которые владелец различает на слух (0.4.83, msg7001).
 *
 *  Зачем разделять. Раньше в озвучку уходил текст исключения: «сервер ответил:
 *  HTTP 403» или английское «Unable to resolve host». Незрячему это шум: из
 *  него не следует, что делать. Подсказка же у разных случаев разная — при
 *  отказе доступа проверять интернет бессмысленно, надо входить. */
enum class NetFail {
    /** Нет связи: имя не разрешилось, соединение не установилось, SSL не прошёл. */
    NO_NET,

    /** Сервер не ответил вовремя или ответил своей поломкой (5xx, 408, 429). */
    NO_ANSWER,

    /** Сервер ответил и отказал в доступе (4xx, кроме 401 — у того свой путь). */
    REFUSED,
}

/** Вид неудачи по исключению сети. Таймаут — «не отвечает» (сервер есть, но
 *  молчит), всё остальное считаем отсутствием связи: так безопаснее — обещать
 *  «попробуй позже» там, где сети нет вовсе, значит гонять человека зря. */
private fun netFailOf(e: Exception): NetFail =
    if (e is java.net.SocketTimeoutException) NetFail.NO_ANSWER else NetFail.NO_NET

/** Вид неудачи по коду ответа. 5xx — поломка сервера, 408 и 429 — «занят»:
 *  и то и другое лечится ожиданием. Остальные отказы (403, 404, 400) —
 *  «не пустил»: ждать бессмысленно, надо входить или менять адрес. */
private fun httpFail(code: Int): NetFail =
    if (code >= 500 || code == 408 || code == 429) NetFail.NO_ANSWER else NetFail.REFUSED

/** Технический текст отказа — только для журнала: в озвучку он не попадает. */
private fun httpFailText(code: Int): String = "сервер ответил: HTTP $code"

/** Короткая причина для строки-состояния: «Не догрузилось: нет связи с интернетом». */
fun netReason(c: Context, e: Throwable?): String = c.getString(
    when ((e as? OpdsException)?.fail) {
        NetFail.NO_NET -> R.string.net_no_internet_short
        NetFail.NO_ANSWER -> R.string.net_no_answer_short
        NetFail.REFUSED -> R.string.net_refused_short
        else -> R.string.net_unknown_short
    }
)

/** Готовый ответ владельцу: что случилось и что делать. [book] — речь о
 *  скачивании книги, иначе о ленте каталога: советы у них разные. */
fun netText(c: Context, e: Throwable?, book: Boolean): String {
    val fail = (e as? OpdsException)?.fail
    val id = when {
        book && fail == NetFail.NO_NET -> R.string.net_book_no_internet
        book && fail == NetFail.NO_ANSWER -> R.string.net_book_no_answer
        book && fail == NetFail.REFUSED -> R.string.net_book_refused
        book -> R.string.net_book_unknown
        fail == NetFail.NO_NET -> R.string.net_feed_no_internet
        fail == NetFail.NO_ANSWER -> R.string.net_feed_no_answer
        fail == NetFail.REFUSED -> R.string.net_feed_refused
        else -> R.string.net_feed_unknown
    }
    return c.getString(id)
}

/** Библиотека просит вход (#20): сервер ответил 401 с Basic-заголовком
 *  (`www-authenticate: Basic`). Отдельный тип нужен, чтобы каталог не показывал
 *  «ошибку», а спросил имя и пароль и повторил ту же страницу. */
class OpdsNeedLogin(val url: String) : OpdsException("библиотека просит вход")

/** Формат файла книги, который каталог отдаёт на скачивание. BookVoice читает
 *  FB2/EPUB/TXT/PDF; остальные (mobi/rtf/html/doc, PDF внутри RAR) качаются
 *  с пометкой «не читается» (msg4665) — [label] несёт её текстом. */
data class OpdsFormat(val label: String, val ext: String, val url: String)

/** Переход на другой OPDS-раздел: «Все книги автора…» / «Все книги серии…». */
data class OpdsRelated(val label: String, val url: String)

/** Читаемые форматы каталога: ключ (он же хранится в настройке формата) — название.
 *  Из этого списка собирается выбор «формат для скачивания» в настройках, поэтому
 *  нечитаемые форматы (mobi/rtf/doc) сюда не входят: по умолчанию качать
 *  то, что потом не откроется, — плохая настройка. Скачать их всё равно можно —
 *  они приходят в списке форматов книги (msg4665). docx/odt/html тут с msg5025:
 *  их читалка теперь разбирает. */
val OPDS_READABLE_FORMATS =
    listOf(
        "fb2" to "FB2", "epub" to "EPUB", "txt" to "TXT", "pdf" to "PDF",
        "docx" to "DOCX", "odt" to "ODT", "html" to "HTML",
    )

fun opdsFormatLabel(key: String): String =
    OPDS_READABLE_FORMATS.firstOrNull { it.first == key }?.second ?: key.uppercase()

sealed class OpdsItem {
    abstract val title: String

    /** Папка каталога: ведёт на другую OPDS-ленту. [note] — строка-пояснение,
     *  которую каталог прикладывает к разделу («837 новых книг», «Новые
     *  поступления за неделю»…) — показываем её второй строкой, как в читалках. */
    data class Folder(
        override val title: String,
        val url: String,
        val note: String? = null,
    ) : OpdsItem()

    /** Книга. [downloads] — все форматы, что отдаёт каталог: сначала читаемые,
     *  потом помеченные «не читается» (msg4665); [url]/[ext] — первый читаемый
     *  (или первый вообще, если читаемых нет) как запасной адрес.
     *  [annotation], [genres], [authors] приходят
     *  в ленте целиком — для страницы книги. */
    data class Book(
        override val title: String,
        val authors: List<String> = emptyList(),
        val url: String = "",
        val ext: String = "",
        val genres: List<String> = emptyList(),
        val annotation: String? = null,
        /** Аннотация с сохранёнными тегами (<a href> и т.п.) — для кликабельных
         *  ссылок на странице книги ([annotation] — тот же текст без тегов). */
        val annotationHtml: String? = null,
        val downloads: List<OpdsFormat> = emptyList(),
        /** Раздел «Все книги автора…», если каталог его отдаёт. */
        val authorFeed: OpdsRelated? = null,
        /** Раздел «Все книги серии…», если книга в серии и каталог его отдаёт. */
        val seriesFeed: OpdsRelated? = null,
        /** Веб-страница книги в каталоге («Перейти на сайт»). */
        val siteUrl: String? = null,
        /** У Coollib (22.11.2026) заблокированные правообладателем книги
         *  приходят БЕЗ acquisition-ссылки и без type="text/html", но с
         *  <rights>«Заблокировано! Скачивание невозможно»</rights>. Отдельного
         *  знака в модели нет — пачка считает книгой без файла запись, у
         *  которой нет files, но есть сюда (страница сайта). Флибустовские
         *  навигационные папки так не считаются: у них нет ни <rights>,
         *  ни text/html-ссылки. */
    ) : OpdsItem() {
        /** Первый автор — для строки списка (вся страница книги хранит [authors]). */
        val author: String? get() = authors.firstOrNull()?.takeIf { it.isNotBlank() }
    }
}

data class OpdsFeed(
    val title: String,
    val items: List<OpdsItem>,
    val nextUrl: String?,
    /** Шаблон поиска вида /search?q={searchTerms}, если каталог его отдаёт. */
    val searchTemplate: String?,
    val searchDescription: String? = null,
)

/** Настройки: сохранённые каталоги (имя + адрес). Живут в prefs "reader". */
object OpdsPrefs {
    const val KEY_SOURCES = "opds_sources"
    private const val KEY_MIRROR_MIGRATED = "opds_mirror_https_migrated"

    /**
     * Флибуста работает ТОЛЬКО по http (проверено 07.10.2026 с домашней сети
     * Сергея): по https адрес молчит или отвечает 502 и через Tor-клиент, и без
     * него, а по http каталог приходит за 0,15 с, поиск и скачивание книг
     * работают. Прежде здесь стоял https — из-за него «библиотека не
     * открывалась», и Серж искал причину в блокировках. НЕ возвращать https.
     * Обратная сторона: пароль от «Моей полки» по http идёт открытым текстом —
     * об этом предупреждает `catalog_login_insecure` (проверка в
     * [CatalogActivity.askLogin]).
     */
    val DEFAULT_URL = "http://flibusta.is/opds"

    /** УПРАЗДНЁН 20.11.2026 (Серж: объединить папку книг и папку скачивания —
     *  «пускай всё в одну папку качается, в нашу для книг»). Каталог качает в
     *  [LibraryActivity.KEY_TREE]; константа осталась только чтобы подмести
     *  старое значение у тех, кто её выбирал. НОВЫМ кодом не читать. */
    const val KEY_DL_DIR = "opds_dl_dir"

    /** Формат для большой кнопки «Скачать»: fb2/epub/txt (#45). */
    const val KEY_DL_FMT = "opds_dl_fmt"
    const val DEFAULT_DL_FMT = "fb2"

    /** Мёртвое зеркало (msg1776): flibusta.site не работает. Не сеем при чистой
     *  установке и вычищаем у тех, у кого запись успела появиться от старых версий. */
    private const val DEAD_URL = "https://flibusta.site/opds"

    private const val MIRROR_URL = "https://n.flibusta.is/opds"
    private const val LEGACY_MIRROR_URL = "http://n.flibusta.is/opds"

    /** Coollib (Сергей попросил третьим каталогом). Адрес он назвал по http, но
     *  сервер сам переводит на https — берём сразу https, чтобы вход в «Мою
     *  полку» не ругался на незашифрованный пароль (catalog_login_insecure).
     *  Проверено живым запросом: /opds отвечает 200 и отдаёт ленту OPDS. */
    private const val COOLLIB_URL = "https://coollib.net/opds"

    /** Стартовый набор: живые зеркала. Запасное (flibusta.site) не работает —
     *  убрано (msg1776), чтобы не плодить мёртвые записи при чистой установке. */
    private val DEFAULT_SOURCES = listOf(
        "Flibusta" to DEFAULT_URL,
        "Flibusta (зеркало)" to MIRROR_URL,
        "Coollib" to COOLLIB_URL,
    )

    data class Source(val name: String, val url: String)

    fun sources(context: Context): List<Source> {
        val raw = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
            .getString(KEY_SOURCES, null)
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url").ifBlank { return@mapNotNull null }
                Source(o.optString("name").ifBlank { url }, url)
            }
        }.getOrElse { emptyList() }
    }

    /** Начальный набор сохраняем один раз. Миграция старого зеркала разрешает
     *  HTTPS и оставляет пользователю возможность изменить адрес вручную. */
    fun ensureDefaults(context: Context) {
        val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_MIRROR_MIGRATED, false) && prefs.contains(KEY_SOURCES)) return
        val list = if (!prefs.contains(KEY_SOURCES)) DEFAULT_SOURCES.map { (name, url) -> Source(name, url) }
        else sources(context).map { if (it.url == LEGACY_MIRROR_URL) it.copy(url = MIRROR_URL) else it }
            .distinctBy { it.url }.filterNot { it.url == DEAD_URL }
        save(context, list)
        prefs.edit { putBoolean(KEY_MIRROR_MIGRATED, true) }
    }

    fun add(context: Context, name: String, url: String) {
        val list = sources(context).filterNot { it.url == url }.toMutableList()
        list.add(Source(name.ifBlank { hostOf(url) }, url.trim()))
        save(context, list)
    }

    fun remove(context: Context, url: String) {
        save(context, sources(context).filterNot { it.url == url })
    }

    /** Изменить каталог на месте (сохранить позицию в списке): новое имя и/или
     *  адрес. Если адрес сменился на уже существующий у другого каталога —
     *  дубликат убираем, чтобы не было двух записей с одним адресом. */
    fun update(context: Context, oldUrl: String, name: String, newUrl: String) {
        val list = sources(context).toMutableList()
        val idx = list.indexOfFirst { it.url == oldUrl }
        if (idx < 0) return
        list.removeAt(idx)
        val finalUrl = newUrl.trim()
        list.removeAll { it.url == finalUrl }
        list.add(idx.coerceAtMost(list.size), Source(name.ifBlank { hostOf(finalUrl) }, finalUrl))
        save(context, list)
    }

    /** Переместить каталог в списке (delta = -1 выше, +1 ниже). Сохраняет
     *  порядок: первое зеркало всегда сверху и легко достаётся. */
    fun move(context: Context, url: String, delta: Int) {
        val list = sources(context).toMutableList()
        val idx = list.indexOfFirst { it.url == url }
        if (idx < 0) return
        val to = (idx + delta).coerceIn(0, list.lastIndex)
        if (to == idx) return
        val item = list.removeAt(idx)
        list.add(to, item)
        save(context, list)
    }

    private fun save(context: Context, list: List<Source>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("url", it.url)) }
        context.getSharedPreferences("reader", Context.MODE_PRIVATE).edit { putString(KEY_SOURCES, arr.toString()) }
    }

    fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrElse { url }

    fun catalogUrl(input: String): String? {
        val trimmed = input.trim().takeIf { it.isNotEmpty() } ?: return null
        val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val url = candidate.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.newBuilder().fragment(null).build().toString()
    }
}

/**
 * Тонкий GET: скачивает страницу/файл, редиректы разворачивает OkHttp.
 * Имена резолвит системный DNS — как любое другое приложение на телефоне.
 * (DNS-обход через DoH убран: случай «каталог не открывался» был вызван
 * выключенным доступом приложения к интернету, а не сетью.)
 */
object OpdsNet {
    private const val UA = "Mozilla/5.0 (Linux; Android) BookVoice/0.3.26 OPDS"

    /** Клиент каталога: обычный системный DNS. */
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder().removeHeader("Authorization")
            request.tag(Context::class.java)?.let { context ->
                OpdsAuth.headerFor(context, request.url.toString())?.let { builder.header("Authorization", it) }
            }
            chain.proceed(builder.build())
        }
        .build()

    private val feedClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Для «Проверить каталог»: таймауты короче, чтобы не держать незрячего
     *  у зависшего зеркала. */
    private val pingClient = client.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Собрать запрос: обычные заголовки плюс, если для этого хоста сохранён вход,
     *  `Authorization: Basic …` (#20). Чужому хосту пароль не уходит — см. [OpdsAuth]. */
    private fun request(c: Context, url: String, accept: String?): Request {
        val b = Request.Builder().url(url).header("User-Agent", UA).tag(Context::class.java, c.applicationContext)
        if (accept != null) b.header("Accept", accept)
        return b.build()
    }

    private fun readFeed(c: Context, url: String, accept: String, http: OkHttpClient): Pair<String, OpdsFeed> {
        try {
            http.newCall(request(c, url, accept)).execute().use { resp ->
                if (resp.code == 401) throw OpdsNeedLogin(resp.request.url.toString())
                if (!resp.isSuccessful) throw OpdsException(httpFailText(resp.code), httpFail(resp.code))
                // url последнего запроса — после редиректов; по нему резолвим ссылки фида.
                val finalUrl = resp.request.url.toString()
                val input = resp.body?.byteStream() ?: throw OpdsException("сервер не прислал тело")
                return finalUrl to OpdsParser.parse(finalUrl, input)
            }
        } catch (e: OpdsException) {
            throw e
        } catch (e: XmlPullParserException) {
            throw e
        } catch (e: Exception) {
            throw OpdsException(e.message ?: "нет связи с сервером", netFailOf(e))
        }
    }

    internal fun feed(c: Context, url: String, accept: String, discoverSearch: Boolean = true): OpdsFeed {
        val (finalUrl, feed) = withMirror(c, url) { readFeed(c, it, accept, feedClient) }
        val description = feed.searchDescription ?: return feed
        if (feed.searchTemplate != null || !discoverSearch) return feed
        val search = try {
            readFeed(c, description, "application/opensearchdescription+xml, application/xml, text/xml", pingClient)
                .second.searchTemplate
        } catch (e: OpdsException) {
            if (e is OpdsNeedLogin && OpdsAuth.origin(e.url) == OpdsAuth.origin(finalUrl)) throw e
            null
        } catch (_: XmlPullParserException) {
            null
        }
        return feed.copy(searchTemplate = search)
    }

    private inline fun <T> withMirror(c: Context, url: String, load: (String) -> T): T {
        try {
            return load(url)
        } catch (e: OpdsException) {
            if (e is OpdsNeedLogin || e.fail == NetFail.REFUSED || OpdsAuth.hasFor(c, url)) throw e
            val original = url.toHttpUrlOrNull() ?: throw e
            val fallback = when (original.host) {
                "coollib.net" -> original.newBuilder().host("coollib.com")
                "n.flibusta.is" -> if (original.isHttps) original.newBuilder().scheme("http").port(80) else throw e
                else -> throw e
            }.build().toString()
            if (OpdsAuth.hasFor(c, fallback)) throw e
            return load(fallback)
        }
    }

    /** Загрузка файла с прогрессом (msg1264). Тело читаем кусками, после каждого
     *  зовём [onProgress](прочитано, всего). «Всего» — из заголовка Content-Length;
     *  если сервер размер не прислал (total = -1), точный процент невозможен.
     *
     *  [isCancelled] — владелец нажал «Отменить» в уведомлении (0.4.83, msg7004):
     *  проверяем на каждом куске и выходим через [DownloadCancelled]. */
    fun downloadTo(
        c: Context,
        url: String,
        accept: String,
        target: File,
        onProgress: (read: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean = { false },
    ) = withMirror(c, url) { downloadUrl ->
        try {
            if (isCancelled()) throw DownloadCancelled()
            client.newCall(request(c, downloadUrl, accept)).execute().use { resp ->
                if (resp.code == 401) throw OpdsNeedLogin(resp.request.url.toString())
                if (!resp.isSuccessful) throw OpdsException(httpFailText(resp.code), httpFail(resp.code))
                val body = resp.body ?: throw OpdsException("сервер не прислал тело")
                val total = body.contentLength()
                target.outputStream().use { out ->
                    val input = body.byteStream()
                    val chunk = ByteArray(16 * 1024)
                    var read = 0L
                    while (true) {
                        if (isCancelled()) throw DownloadCancelled()
                        val n = input.read(chunk)
                        if (n < 0) break
                        out.write(chunk, 0, n)
                        read += n
                        onProgress(read, total)
                    }
                }
            }
        } catch (e: DownloadCancelled) {
            throw e
        } catch (e: OpdsException) {
            throw e
        } catch (e: Exception) {
            throw OpdsException(e.message ?: "нет связи с сервером", netFailOf(e))
        }
    }

    /** Проверяем, что адрес отдаёт читаемый каталог или описание поиска. */
    fun check(c: Context, url: String): String? {
        return try {
            withMirror(c, url) { readFeed(c, it, "application/atom+xml, application/xml, */*", pingClient) }
            null
        } catch (_: OpdsNeedLogin) {
            c.getString(R.string.catalog_need_login)
        } catch (e: Exception) {
            netReason(c, e)
        }
    }

}

/**
 * Разбор OPDS/Atom-ленты. Лента обычно в UTF-8; названия и ссылки
 * извлекаем без тяжёлого DOM — одним проходом XmlPullParser.
 */
object OpdsParser {

    private data class Link(
        val href: String,
        val rel: String?,
        val type: String?,
        val title: String? = null,
    )

    fun parse(finalUrl: String, input: InputStream): OpdsFeed {
        val p = Xml.newPullParser()
        p.setInput(input, null)
        if (p.nextTag() != XmlPullParser.START_TAG) throw OpdsException("пустой каталог")
        if (p.name == "OpenSearchDescription") return parseOpenSearch(finalUrl, p)
        if (p.name != "feed" && p.name != "entry") throw OpdsException("ответ сервера не является каталогом OPDS")

        var feedTitle = ""
        var searchTemplate: String? = null
        var searchDescription: String? = null
        var nextUrl: String? = null
        val items = ArrayList<OpdsItem>()

        // Текущая запись <entry>.
        var inEntry = false
        var eTitle = ""
        val eAuthors = ArrayList<String>()
        val eGenres = ArrayList<String>()
        var eContent: String? = null
        var eSummary: String? = null
        var eRights = ""
        val eLinks = ArrayList<Link>()
        val feedBase = xmlBase(finalUrl, p)
        var entryBase = feedBase

        fun resolve(href: String): String = URL(URL(finalUrl), href).toString()

        /** Аннотация книги: длинное пояснение в <content> (или краткое в <summary>). */
        fun annotationOf(): String? = listOfNotNull(eContent, eSummary)
            .firstOrNull { it.isNotBlank() }
            ?.let(::cleanText)
            ?.takeIf { it.isNotBlank() }

        /** HTML аннотации с сохранёнными тегами — ссылки делаем кликабельными. */
        fun annotationHtmlOf(): String? = listOfNotNull(eContent, eSummary)
            .firstOrNull { it.isNotBlank() }
            ?.let(::lightClean)
            ?.takeIf { it.isNotBlank() }

        /** Подпись раздела: короткое <content type="text"> («837 новых книг»…). */
        fun noteOf(): String? = eContent
            ?.let(::cleanText)
            ?.takeIf { it.isNotBlank() }

        /** Имя записи: каталоги вписывают его в заголовок с разметкой — у Coollib
         *  «Книги автора  \n   Thanaton» (22.11.2026). Пробельные дыры схлопываем
         *  здесь, у источника: тогда и список, и страница книги, и имя папки
         *  пачки (cleanFeedTitle берёт заголовок ленты) слышат чистое имя. */
        fun entryTitle(): String = eTitle.replace(Regex("\\s+"), " ").trim()

        /** Связанный раздел среди related-ссылок: «Все книги автора…» / серии… */
        fun relatedFeed(kw: String): OpdsRelated? =
            eLinks.asSequence()
                .filter { it.rel == "related" && it.type?.contains("atom+xml") == true }
                .firstOrNull { it.title?.contains(kw, ignoreCase = true) == true }
                ?.let { OpdsRelated(it.title ?: "", resolve(it.href)) }

        /** Веб-страница книги в каталоге (rel=alternate, text/html) — «Перейти на сайт». */
        fun siteHref(): String? {
            val alts = eLinks.filter { it.rel == "alternate" && it.type?.contains("html") == true }
            if (alts.isEmpty()) return null
            val hit = alts.firstOrNull { it.title?.contains("сайте", ignoreCase = true) == true }
                ?: alts.firstOrNull { it.href.contains("/b/", ignoreCase = true) }
                ?: alts.first()
            return resolve(hit.href)
        }

        fun flushEntry() {
            if (eTitle.isBlank()) return
            // Acquisition-ссылки (файлы) делают запись «книгой». Читаем форматы в
            // предпочтительном порядке, остальное (related/сайт) собираем отдельно.
            val acq = eLinks.filter {
                it.rel?.startsWith("http://opds-spec.org/acquisition") == true
            }
            if (acq.isNotEmpty()) {
                val fmts = LinkedHashMap<String, OpdsFormat>()
                for (l in acq) {
                    val key = formatKey(l.type) ?: continue
                    if (!fmts.containsKey(key)) {
                        fmts[key] = OpdsFormat(formatLabel(key), formatExt(key), resolve(l.href))
                    }
                }
                // Читаемые форматы — первыми, следом нечитаемые (msg4665): первым
                // в списке всегда стоит тот, который потом откроется.
                val ordered = READABLE_FORMATS.mapNotNull { fmts[it] } +
                    OTHER_FORMATS.mapNotNull { fmts[it] }
                val first = acq[0]
                items.add(OpdsItem.Book(
                    title = entryTitle(),
                    // КОПИИ, не сами накопители (msg5443): eAuthors/eGenres — один
                    // список на весь разбор, его чистит начало следующей записи.
                    // Передав ссылку, мы отдавали ВСЕМ книгам ленты автора и жанры
                    // последней записи (Сергей: в списке жанра у всех книг звучал
                    // один автор, «Мирс Эшли» — как раз последняя запись ленты).
                    authors = ArrayList(eAuthors),
                    url = ordered.firstOrNull()?.url ?: resolve(first.href),
                    ext = ordered.firstOrNull()?.ext ?: "",
                    genres = ArrayList(eGenres),
                    annotation = annotationOf(),
                    annotationHtml = annotationHtmlOf(),
                    downloads = ordered,
                    authorFeed = relatedFeed("автор"),
                    seriesFeed = relatedFeed("сери"),
                    siteUrl = siteHref(),
                ))
                return
            }
            val folder = eLinks.firstOrNull { isCatalogLink(it) }
            if (folder != null) {
                val site = eLinks.firstOrNull { it.rel == "alternate" && it.type?.contains("html") == true }
                // Книга без файла (заблокирована) — НЕ папка: у неё есть
                // страница на сайте и <rights> о блокировке. Иначе пачка
                // спутала бы её с навигацией (Coollib, 22.11.2026).
                if (eRights.contains("блокир", ignoreCase = true) ||
                    (eRights.isNotBlank() && site != null && folder.rel?.contains("related") == true)
                ) {
                    items.add(OpdsItem.Book(
                        title = entryTitle(),
                        authors = ArrayList(eAuthors),
                        url = site?.let { resolve(it.href) } ?: "",
                        ext = "",
                        genres = ArrayList(eGenres),
                        annotation = annotationOf(),
                        annotationHtml = annotationHtmlOf(),
                        downloads = emptyList(),
                        authorFeed = relatedFeed("автор"),
                        seriesFeed = relatedFeed("сери"),
                        siteUrl = site?.let { resolve(it.href) },
                    ))
                } else {
                    items.add(OpdsItem.Folder(entryTitle(), resolve(folder.href), noteOf()))
                }
            }
        }

        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (val name = p.name) {
                        "entry" -> {
                            inEntry = true
                            entryBase = xmlBase(feedBase, p)
                            eTitle = ""
                            eAuthors.clear()
                            eGenres.clear()
                            eContent = null
                            eSummary = null
                            eRights = ""
                            eLinks.clear()
                        }
                        "link" -> {
                            val base = xmlBase(if (inEntry) entryBase else feedBase, p)
                            val href = resolveHttp(base, p.getAttributeValue(null, "href"))
                            if (href != null) {
                                if (inEntry) {
                                    eLinks.add(Link(
                                        href,
                                        p.getAttributeValue(null, "rel"),
                                        p.getAttributeValue(null, "type"),
                                        p.getAttributeValue(null, "title"),
                                    ))
                                } else {
                                    val rel = p.getAttributeValue(null, "rel")
                                    val type = p.getAttributeValue(null, "type")?.substringBefore(';')?.trim()
                                    when {
                                        rel == "next" -> nextUrl = resolve(href)
                                        rel == "search" && type == "application/opensearchdescription+xml" ->
                                            searchDescription = href
                                        rel == "search" && searchTemplate == null ->
                                            searchTemplate = normalizeTemplate(href)
                                    }
                                }
                            }
                        }
                        "category" -> {
                            if (inEntry) {
                                val term = p.getAttributeValue(null, "term")
                                val label = p.getAttributeValue(null, "label")
                                val g = label?.takeIf { it.isNotBlank() } ?: term
                                if (!g.isNullOrBlank()) eGenres.add(g)
                            }
                        }
                        "title" -> {
                            val t = readElementText(p).trim()
                            if (inEntry) { if (eTitle.isEmpty()) eTitle = t }
                            else if (feedTitle.isEmpty()) feedTitle = t
                        }
                        "name" -> {
                            if (inEntry) {
                                val n = readElementText(p).trim()
                                if (n.isNotEmpty()) eAuthors.add(n)
                            }
                        }
                        "content" -> {
                            if (inEntry && eContent == null) {
                                eContent = readElementText(p).trim()
                            }
                        }
                        // <rights> у Coollib говорит «Заблокировано!» — по нему
                        // запись считается книгой без файла, а не папкой.
                        "rights" -> {
                            if (inEntry) {
                                val r = readElementText(p).trim()
                                if (r.isNotEmpty()) eRights = r
                            }
                        }
                        "summary" -> {
                            if (inEntry && eSummary == null) {
                                eSummary = readElementText(p).trim()
                            }
                        }
                        // Всё остальное пропускаем по событию.
                        else -> Unit
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (p.name == "entry") {
                        flushEntry()
                        inEntry = false
                    }
                }
                else -> Unit
            }
            event = p.next()
        }

        val finalItems = items.distinctBy { (it as? OpdsItem.Folder)?.url ?: (it as? OpdsItem.Book)?.url }
        return OpdsFeed(
            title = feedTitle.ifBlank { OpdsPrefs.hostOf(finalUrl) },
            items = finalItems,
            nextUrl = nextUrl,
            searchTemplate = searchTemplate,
            searchDescription = searchDescription,
        )
    }

    private fun parseOpenSearch(finalUrl: String, p: XmlPullParser): OpdsFeed {
        val base = xmlBase(finalUrl, p)
        var title = ""
        var template: String? = null
        var priority = 0
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType != XmlPullParser.START_TAG) continue
            when (p.name) {
                "ShortName" -> title = readElementText(p).trim()
                "Url" -> {
                    val rel = p.getAttributeValue(null, "rel") ?: "results"
                    val type = p.getAttributeValue(null, "type")?.substringBefore(';')?.trim()
                    val rank = when (type) {
                        "application/atom+xml" -> 2
                        "application/xml", "text/xml" -> 1
                        else -> 0
                    }
                    if (rank <= priority || "results" !in rel.split(' ')) continue
                    val absolute = resolveHttp(xmlBase(base, p), p.getAttributeValue(null, "template"))
                    val candidate = absolute?.let(::normalizeTemplate) ?: continue
                    template = candidate
                    priority = rank
                }
            }
        }
        return OpdsFeed(title.ifBlank { OpdsPrefs.hostOf(finalUrl) }, emptyList(), null,
            template ?: throw OpdsException("OpenSearch не содержит шаблона поиска OPDS"))
    }

    private fun xmlBase(base: String, p: XmlPullParser): String =
        resolveHttp(base, p.getAttributeValue("http://www.w3.org/XML/1998/namespace", "base")) ?: base

    private fun resolveHttp(base: String, href: String?): String? {
        if (href.isNullOrBlank()) return null
        val absolute = runCatching { URL(URL(base), href.trim()).toString() }.getOrNull() ?: return null
        val url = absolute.toHttpUrlOrNull() ?: return null
        return absolute.takeIf { url.username.isEmpty() && url.password.isEmpty() }
    }

    private val templateParameter = Regex("\\{([^{}]+)\\}")

    private fun normalizeTemplate(template: String): String? {
        if (!template.contains("{searchTerms}") && !template.contains("{searchTerms?}")) return null
        val normalized = templateParameter.replace(template) { match ->
            val parameter = match.groupValues[1]
            when (parameter.removeSuffix("?")) {
                "searchTerms" -> "{searchTerms}"
                "startIndex", "startPage" -> "1"
                "count" -> "20"
                "language" -> "*"
                "inputEncoding", "outputEncoding" -> "UTF-8"
                else -> if (parameter.endsWith('?')) "" else match.value
            }
        }
        return normalized.takeIf { !templateParameter.containsMatchIn(it.replace("{searchTerms}", "")) }
    }

    /** Дочитать элемент до его закрывающего тега и вернуть текст. Считает
     *  вложенные теги (в <content> может лежать HTML), поэтому не обрывается
     *  на первом же закрывающем теге. */
    private fun readElementText(p: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(p.text)
                else -> Unit
            }
        }
        return sb.toString()
    }

    /** HTML/текст из <content> в читабельный текст для озвучки: теги выкидываем,
     *  сущности раскрываем, двойные пробелы и пустые строки схлопываем. */
    private fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        val text = Html.fromHtml(raw.replace(" ", " "), Html.FROM_HTML_MODE_LEGACY)
            .toString()
        return text
            .replace(Regex("[ \\t\\x0B\\f]+"), " ")
            .replace(Regex(" ?\n ?"), "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /** Похоже на [cleanText], но теги (<a href>, <p>, …) сохраняет — нужны для
     *  кликабельных ссылок в аннотации. */
    private fun lightClean(raw: String): String =
        raw.replace(" ", " ")
            .replace(Regex(" *\n *"), "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

    /** Ссылка-каталог: ведёт на другую OPDS-ленту. */
    private fun isCatalogLink(l: Link): Boolean =
        l.type?.contains("atom+xml") == true

    /** Форматы, которые BookVoice умеет читать; порядок = предпочтения списка. */
    private val READABLE_FORMATS = listOf("fb2", "epub", "txt", "pdf", "docx", "odt", "html")

    /** Форматы flibusta, которые BookVoice читать не умеет (msg4665): скачать
     *  можно, открыть — нет. Идут в списке после читаемых, чтобы первым всегда
     *  стоял тот, который откроется. */
    private val OTHER_FORMATS = listOf("mobi", "rtf", "doc", "pdfrar")

    /** Ключ формата по MIME acquisition-ссылки, либо null. Порядок проверок
     *  важен: `pdf+rar` содержит и «pdf», и «rar» — это PDF внутри архива RAR,
     *  распаковщика у нас нет, поэтому отдельный ключ и проверка раньше pdf. */
    private fun formatKey(type: String?): String? = when {
        type == null -> null
        type.contains("pdf+rar") -> "pdfrar"
        // flibusta отдаёт «application/fb2+zip», но канонический тип FB2 —
        // application/x-fictionbook+xml; txt бывает и как text/plain.
        type.contains("fb2") || type.contains("fictionbook") -> "fb2"
        type.contains("epub") -> "epub"
        type.contains("txt") || type.contains("text/plain") -> "txt"
        type.contains("pdf") -> "pdf"
        // Офисные форматы — до «doc»: слово «wordprocessingml» якорь /doc не
        // поймал бы, а вот порядок здесь важен для «opendocument» и xml-типов.
        type.contains("wordprocessingml") -> "docx"
        type.contains("opendocument") -> "odt"
        type.contains("mobipocket") || type.contains("mobi") -> "mobi"
        type.contains("rtf") -> "rtf"
        type.contains("html") -> "html"
        // «doc» без якоря поймал бы и opendocument/wordprocessingml — берём только
        // старый бинарный Word (application/doc, application/msword).
        type.endsWith("/doc") || type.contains("msword") -> "doc"
        else -> null
    }

    /** Расширение скачиваемого файла по ключу формата: у «PDF в RAR» это .rar —
     *  качается именно архив (PDF внутри, распаковать его нам нечем). */
    private fun formatExt(key: String): String = if (key == "pdfrar") ".rar" else ".$key"

    /** Подпись формата для списка. У нечитаемых в самой подписи стоит пометка:
     *  для незрячего пользователя это единственный способ узнать до скачивания,
     *  что книга потом не откроется (msg4665). */
    private fun formatLabel(key: String): String = when (key) {
        "fb2" -> "FB2"
        "epub" -> "EPUB"
        "txt" -> "TXT"
        "pdf" -> "PDF"
        "docx" -> "DOCX"
        "odt" -> "ODT"
        "html" -> "HTML"
        "mobi" -> "MOBI — не читается"
        "rtf" -> "RTF — не читается"
        "doc" -> "DOC — не читается"
        "pdfrar" -> "PDF в RAR — не читается"
        else -> key.uppercase()
    }
}
