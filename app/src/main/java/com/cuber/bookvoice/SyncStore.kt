package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import androidx.core.content.edit
import androidx.core.net.toUri

/**
 * Синхронизация между устройствами (msg6046…6074): в папке облака лежит один
 * маленький файл, который читают и пишут оба устройства. Переносятся МЕСТА
 * чтения, закладки, цитаты и избранное. Файлы книг и настройки синтеза не
 * переносятся сознательно: голоса живут в движках конкретного устройства, и
 * перенесённый голос на другом телефоне не найдётся.
 *
 * Доступ к папке даёт владелец системным выбором папки — ни нашего сервера, ни
 * входа в чужой аккаунт не нужно. Папка должна быть ОДНА и та же на обоих
 * устройствах, иначе они друг друга не найдут; по умолчанию берём уже выбранную
 * папку книг (если она в облаке) или папку резервных копий, чтобы владельцу не
 * приходилось выбирать вторую.
 *
 * Сопоставление книг — по ИМЕНИ ФАЙЛА: книга на каждом устройстве лежит по
 * своему адресу (content://), а имя у неё одно и то же. Ограничение: две разные
 * книги с одинаковым именем файла сольются в одну запись — случай редкий, но он
 * есть, и молчать о нём нельзя.
 *
 * Файл — объединение, а не «наше состояние»: в него пишутся и чужие записи, даже
 * если локально такой книги нет. Иначе устройство без книги стирало бы чужое
 * место (а книга на втором устройстве может появиться позже).
 *
 * Свежесть записи — [BookRecord.lastOpenedAt]: книгу, которую читали, всегда
 * считаем свежее книги, которую только добавили в полку (иначе скан папки на
 * втором устройстве затирал бы место нулём).
 */
object SyncStore {

    const val KEY_ON = "sync_on"
    const val KEY_DIR = "sync_dir"

    /** Переносить и книги (msg6130). Отдельная галочка: заливка полки занимает
     *  место на Диске и время в сети, включать её вместе с местами чтения молча
     *  нельзя. По умолчанию выключена. */
    const val KEY_BOOKS = "sync_books"

    /** Сколько книг лежит на Диске, которых у нас нет (для строки на экране).
     *  -1 — ещё не считали; счёт обновляется при каждом плане и прогоне. */
    private const val KEY_DISK_N = "sync_disk_n"

    private const val KEY_LAST_AT = "sync_last_at"
    private const val KEY_LAST_RESULT = "sync_last_result"

    /** Метки удаления (msg6142): «такую-то книгу удалили тогда-то». Своё «здесь
     *  книги нет» между устройствами не передаётся — иначе пустая полка второго
     *  устройства стирала бы полку первого. Едет только явная метка. */
    private const val KEY_DEL = "sync_del"

    /** Больше двухсот меток не держим: файл синхронизации должен оставаться
     *  маленьким, а книга, удалённая двести удалений назад, уже никому не
     *  встретится. Вытесняем самые старые. */
    private const val DEL_KEEP = 200

    /** Тот же список, что ведёт полка (`hidden_uris` в LibraryActivity): книга,
     *  убранная по метке, не должна вернуться авто-сканом папки. Ключ обязан
     *  совпадать с LibraryActivity.KEY_HIDDEN. */
    private const val KEY_HIDDEN = "hidden_uris"
    /** Что мы знаем о других устройствах (msg6086). Нужно ручному пути: файл
     *  собирается из своей полки, а чужая книга в полку не заводится — без этой
     *  памяти она потерялась бы при отправке файла обратно. */
    private const val KEY_CARRY = "sync_carry"

    /** Имя файла в облачной папке. Видно владельцу в проводнике/Диске — по нему
     *  он понимает, что синхронизация живая. */
    const val FILE_NAME = "BookVoice_sync.json"

    // ——— СИНХРОНИЗАЦИЯ «ФАЙЛ НА УСТАНОВКУ» (08.12.2026, взято из правки
    // участника, pull request #1) ———
    //
    // Проблема: телефон и планшет писали ОДИН общий файл. Записывался он целым
    // содержимым, и пока один устройство держит сетевую паузу, другой успевал
    // перезаписать всё своим снимком — место чтения первого исчезало молча.
    // Теперь у каждой установки СВОЙ файл «BookVoice_sync_<id>.json», а общий
    // старый читается как чередовой источник: обход собирает все файлы папки,
    // сливает их между собой (книги — по «лучшему» снимку, цитаты и метки —
    // объединением) и пишет только свой. Идентификатор установки лежит в
    // noBackupFilesDir: системный бэкап не копирует его на другой телефон,
    // значит восстановленный из бэкапа аппарат получит СВОЙ файл, а не станет
    // писать «от имени» прежнего (тот самый случай клона, которого боится
    // участник).

    /** Имя этого файла установки: BookVoice_sync_<32 шестнадцатеричных>.json. */
    fun ownDocName(c: Context): String = "BookVoice_sync_${installationId(c)}.json"

    private val DOC_RE = Regex("^BookVoice_sync_[0-9a-f]{32}\\.json$")

    /** Общий файл старой схемы или пофайловый любого телефона? */
    fun isSyncDoc(name: String): Boolean = name == FILE_NAME || DOC_RE.matches(name)

    /** Постоянный id установки. noBackupFilesDir не участвует в системном
     *  облачном бэкапе и не переезжает с восстановлением — за то и выбран. */
    private fun installationId(c: Context): String = synchronized(this) {
        val f = java.io.File(c.noBackupFilesDir, "sync-installation")
        val saved = runCatching { if (f.isFile) f.readText().trim() else "" }.getOrDefault("")
        if (DOC_RE.matches("BookVoice_sync_$saved.json")) return@synchronized saved
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(id)
        }
        id
    }

    private const val KIND = "bvsync"
    private const val VERSION = 1

    // ---------------- Облако: Гугл или Яндекс ----------------
    //
    // Файл синхронизации и книги лежат в папке приложения облака. Способы разные
    // (у Яндекса — REST Диска, у Гугла — Drive API), а работа одна и та же,
    // поэтому оба приводятся к одному виду [Cloud]: прогон не знает, чьё облако.

    /** Файл синхронизации: тело или причина отказа. */
    private class Remote(val body: String? = null, val error: String? = null)

    /** Одна книга в облаке. */
    private class RemoteFile(val name: String, val size: Long)

    /** Содержимое папки книг. */
    private class RemoteList(val list: List<RemoteFile> = emptyList(), val error: String? = null)

    /** Папка приложения в облаке — всё, что нужно прогону. */
    private interface Cloud {
        /** Чьё облако — для журнала. */
        val title: String

        fun read(c: Context): Remote
        fun write(c: Context, body: String): String?
        // 08.12.2026 («файл на установку»): список файлов синхронизации и
        // чтение/запись ПО ИМЕНИ. Старые read/write остаются запасным путём.
        fun listDocs(c: Context): RemoteList
        fun readDoc(c: Context, name: String): Remote
        fun writeDoc(c: Context, name: String, body: String): String?
        fun listBooks(c: Context): RemoteList
        fun ensureBooks(c: Context): String?
        fun ensureTrash(c: Context): String?
        fun uploadBook(c: Context, name: String, src: File): String?
        fun downloadBook(c: Context, name: String, dest: File): String?
        fun moveToTrash(c: Context, name: String): String?
    }

    private object YandexCloud : Cloud {
        override val title = "Яндекс"
        override fun read(c: Context) = YandexDisk.read(c).let { Remote(it.body, it.error) }
        override fun write(c: Context, body: String) = YandexDisk.write(c, body)
        override fun listDocs(c: Context) = YandexDisk.listSync(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun readDoc(c: Context, name: String) =
            YandexDisk.readNamed(c, name).let { Remote(it.body, it.error) }
        override fun writeDoc(c: Context, name: String, body: String) =
            YandexDisk.writeNamed(c, name, body)
        override fun listBooks(c: Context) = YandexDisk.listBooks(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun ensureBooks(c: Context) = YandexDisk.ensureBooks(c)
        override fun ensureTrash(c: Context) = YandexDisk.ensureTrash(c)
        override fun uploadBook(c: Context, name: String, src: File) = YandexDisk.uploadBook(c, name, src)
        override fun downloadBook(c: Context, name: String, dest: File) = YandexDisk.downloadBook(c, name, dest)
        override fun moveToTrash(c: Context, name: String) = YandexDisk.moveToTrash(c, name)
    }

    private object GoogleCloud : Cloud {
        override val title = "Google"
        override fun read(c: Context) = GoogleDrive.read(c).let { Remote(it.body, it.error) }
        override fun write(c: Context, body: String) = GoogleDrive.write(c, body)
        override fun listDocs(c: Context) = GoogleDrive.listSync(c).let {
            RemoteList(it.list.map { n -> RemoteFile(n, 0L) }, it.error)
        }
        override fun readDoc(c: Context, name: String) =
            GoogleDrive.readNamed(c, name).let { Remote(it.body, it.error) }
        override fun writeDoc(c: Context, name: String, body: String) =
            GoogleDrive.writeNamed(c, name, body)
        override fun listBooks(c: Context) = GoogleDrive.listBooks(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun ensureBooks(c: Context) = GoogleDrive.ensureBooks(c)
        override fun ensureTrash(c: Context) = GoogleDrive.ensureTrash(c)
        override fun uploadBook(c: Context, name: String, src: File) = GoogleDrive.uploadBook(c, name, src)
        override fun downloadBook(c: Context, name: String, dest: File) = GoogleDrive.downloadBook(c, name, dest)
        override fun moveToTrash(c: Context, name: String) = GoogleDrive.moveToTrash(c, name)
    }

    /** Свой сервер (24.12.2026). Третья дверь наружу: человек поднимает NextCloud,
     *  ownCloud или простую шару у себя, и ни один чужой аккаунт в синхронизации
     *  не участвует. Всё, чем прогон отличается от Яндекса, спрятано в [WebDav]. */
    private object WebDavCloud : Cloud {
        override val title = "WebDAV"
        override fun read(c: Context) = WebDav.readLegacy(c).let { Remote(it.body, it.error) }
        override fun write(c: Context, body: String) = WebDav.writeLegacy(c, body)
        override fun listDocs(c: Context) = WebDav.listSync(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun readDoc(c: Context, name: String) =
            WebDav.read(c, name).let { Remote(it.body, it.error) }
        override fun writeDoc(c: Context, name: String, body: String) =
            WebDav.write(c, name, body)
        override fun listBooks(c: Context) = WebDav.listBooks(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun ensureBooks(c: Context) = WebDav.ensureBooks(c)
        override fun ensureTrash(c: Context) = WebDav.ensureTrash(c)
        override fun uploadBook(c: Context, name: String, src: File) = WebDav.uploadBook(c, name, src)
        override fun downloadBook(c: Context, name: String, dest: File) = WebDav.downloadBook(c, name, dest)
        override fun moveToTrash(c: Context, name: String) = WebDav.moveToTrash(c, name)
    }

    // Место синхронизации выбирает владелец: Google, Яндекс, свой сервер (WebDAV)
    // или папка. Раньше приложение решало само (Гугл, если вход есть, иначе Яндекс,
    // иначе папка), и в подсказках при этом оставался «Яндекс.Диск» — человек читал
    // одно, а файл уезжал в другое место (разбор 28.09.2026).

    /** Выбранное место. null — владелец ещё не выбирал (старые настройки). */
    fun chosen(c: Context): String? =
        prefs(c).getString(KEY_CLOUD, null)?.takeIf { it.isNotBlank() }

    fun setChosen(c: Context, kind: String) {
        prefs(c).edit { putString(KEY_CLOUD, kind) }
    }

    /** Каким местом работаем: выбор владельца, а пока его нет — по входам
     *  (Google, иначе Яндекс, иначе свой сервер, иначе папка). Догадку НЕ
     *  запоминаем: иначе она застыла бы и потом мешала человеку войти в другое
     *  облако. Сервер стоит перед папкой нарочно: папку всегда надо выбрать
     *  руками, а адрес человек задал осмысленно. */
    fun kind(c: Context): String = chosen(c) ?: when {
        GoogleDrive.connected(c) -> CLOUD_GOOGLE
        YandexDisk.connected(c) -> CLOUD_YANDEX
        WebDav.connected(c) -> CLOUD_WEBDAV
        else -> CLOUD_FOLDER
    }

    /** Подключено ли выбранное место: облако — по входу, папка — по выбору папки. */
    fun ready(c: Context): Boolean = when (kind(c)) {
        CLOUD_GOOGLE -> GoogleDrive.connected(c)
        CLOUD_YANDEX -> YandexDisk.connected(c)
        CLOUD_WEBDAV -> WebDav.connected(c)
        else -> folderFor(c) != null
    }

    /** Чьё облако подключено к работе; null — работать через облако нельзя (место
     *  не выбрано, выбран Яндекс без входа, папка и т. п.). */
    private fun cloudFor(c: Context): Cloud? = when (kind(c)) {
        CLOUD_GOOGLE -> if (GoogleDrive.connected(c)) GoogleCloud else null
        CLOUD_YANDEX -> if (YandexDisk.connected(c)) YandexCloud else null
        CLOUD_WEBDAV -> if (WebDav.connected(c)) WebDavCloud else null
        else -> null
    }

    /** Почему выбранное облако не работает. null — работает. */
    private fun cloudWhy(c: Context): String? = when (kind(c)) {
        CLOUD_GOOGLE -> if (GoogleDrive.connected(c)) null
        else c.getString(R.string.sync_cloud_lost, c.getString(R.string.google_title))
        CLOUD_YANDEX -> if (YandexDisk.connected(c)) null
        else c.getString(R.string.sync_cloud_lost, c.getString(R.string.yandex_title))
        // У сервера нет «входа заново»: там адрес и пароль, и чинится это
        // вводом, а не браузером — поэтому строка своя, а не sync_cloud_lost.
        CLOUD_WEBDAV -> if (WebDav.connected(c)) null
        else c.getString(R.string.webdav_lost)
        else -> null
    }

    /** Почему прогон сейчас не пойдёт. null — всё готово. */
    fun trouble(c: Context): String? {
        cloudWhy(c)?.let { return it }
        if (cloudFor(c) != null) return null
        return if (folderFor(c) == null) c.getString(R.string.sync_err_no_dir) else null
    }

    /** Почему книги сейчас не поедут. null — можно. */
    fun booksTrouble(c: Context): String? {
        cloudWhy(c)?.let { return it }
        return if (cloudFor(c) == null) c.getString(R.string.sync_books_need_cloud) else null
    }

    const val CLOUD_GOOGLE = "google"
    const val CLOUD_YANDEX = "yandex"
    const val CLOUD_FOLDER = "folder"

    /** Свой сервер по WebDAV (24.12.2026) — адрес задаёт сам владелец. */
    const val CLOUD_WEBDAV = "webdav"

    /** Ключ: выбранное место синхронизации (google, yandex, folder, webdav). */
    private const val KEY_CLOUD = "sync_cloud"

    /** Один прогон за раз: автосинхронизация может позваться и с полки, и из
     *  читалки почти одновременно. */
    private val running = AtomicBoolean(false)

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ON, false)


    fun dirUri(c: Context): Uri? =
        prefs(c).getString(KEY_DIR, null)?.let { it.toUri() }

    fun setDir(c: Context, tree: Uri) {
        prefs(c).edit { putString(KEY_DIR, tree.toString()) }
    }

    /** Переносим ли и книги, или только места чтения. */
    fun booksOn(c: Context): Boolean = prefs(c).getBoolean(KEY_BOOKS, false)

    /** Сколько книг на Диске нет у нас. -1 — ещё не считали. */
    fun diskNew(c: Context): Int = prefs(c).getInt(KEY_DISK_N, -1)

    private fun setDiskNew(c: Context, n: Int) {
        prefs(c).edit { putInt(KEY_DISK_N, n) }
    }

    fun lastAt(c: Context): Long = prefs(c).getLong(KEY_LAST_AT, 0L)

    fun lastResult(c: Context): String? = prefs(c).getString(KEY_LAST_RESULT, null)

    /** Папка, которой пользуемся: своя выбранная, иначе папка книг (если она в
     *  облаке), иначе папка резервных копий. null — выбирать придётся руками. */
    fun folderFor(c: Context): Uri? {
        dirUri(c)?.let { return it }
        prefs(c).getString(LibraryActivity.KEY_TREE, null)?.let {
            val u = it.toUri()
            if (isCloud(u)) return u
        }
        return BackupStore.dirUri(c)
    }

    /** Папка в облаке или просто на телефоне. Провайдеры локальных мест
     *  (память телефона, SD-карта, «Загрузки») облаком не являются: файл в такой
     *  папке на второе устройство не поедет, и обещать обратное нельзя. */
    fun isCloud(tree: Uri): Boolean {
        val a = tree.authority ?: return false
        return a != "com.android.externalstorage.documents" &&
            a != "com.android.providers.downloads.documents" &&
            a != "com.android.providers.media.documents"
    }

    /** Фоновой прогон: не ждём результата, уходим сразу — синхронизация не должна
     *  держать ни открытие полки, ни выход из книги.
     *
     *  0.4.87 (msg7031): решение Сергея и разбор журнала 25.09.2026.
     *
     *  Фон возит только ЛЁГКОЕ: места чтения, закладки, цитаты, метки удаления —
     *  это килобайты. Книги (десятки мегабайт) фоном не заливаются вовсе: они
     *  уезжают по кнопке «Синхронизировать сейчас», когда владелец сам решил,
     *  что пора. Так делают и другие читалки: FBReader синхронизирует места и
     *  закладки, а книги лежат в облаке и качаются по требованию.
     *
     *  Ограничение «не чаще пяти минут» — от дребезга, а не ради экономии:
     *  фон запускается на каждом показе полки, а полка «показывается» и при
     *  каждом возврате из окна настроек. Лёгкий прогон стоит копейки, но дёргать
     *  сеть на каждом шаге незачем.
     *
     *  Нет сети — молча пропускаем: ни попытки соединения, ни строки в журнале.
     *  Накопленное не теряется: файл синхронизации собирается из текущего
     *  состояния телефона при следующем прогоне. */
    fun auto(c: Context) {
        if (!enabled(c)) return
        val app = c.applicationContext
        val now = System.currentTimeMillis()
        val last = prefs(app).getLong(KEY_LAST_AUTO, 0L)
        if (now - last < AUTO_MIN_GAP_MS) {
            Diag.log(
                app, "sync",
                "фоновая синхронизация пропущена: прошлая была ${(now - last) / 1000} с назад"
            )
            return
        }
        if (!online(app)) {
            Diag.log(app, "sync", "фоновая синхронизация пропущена: сети нет")
            return
        }
        prefs(app).edit { putLong(KEY_LAST_AUTO, now) }
        Thread { runCatching { sync(app, withBooks = false) } }.start()
    }

    /** Есть ли сейчас сеть (0.4.87, msg7031). Разрешение ACCESS_NETWORK_STATE —
     *  обычное, спрашивать у владельца нечего. Ошибку чтения состояния считаем
     *  «сеть есть»: пусть прогон попробует и честно скажет, что не вышло. */
    private fun online(c: Context): Boolean = runCatching {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching true
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** Промежуток между фоновыми прогонами (5 минут) и засечка последнего. */
    private const val AUTO_MIN_GAP_MS = 5 * 60 * 1000L
    private const val KEY_LAST_AUTO = "sync_last_auto_at"

    data class Result(
        /** Сколько книг обновилось у нас («забрал»). */
        val got: Int,
        /** Сколько книг с нашим местом уехало в файл («отправил»). */
        val sent: Int,
        /** Сколько цитат добавилось из файла. */
        val quotes: Int,
        /** null — получилось; иначе причина, которую показываем владельцу. */
        val error: String?,
        /** Сколько книг уехало на Диск в этом прогоне (msg6130). */
        val booksUp: Int = 0,
        /** Сколько книг залить не удалось (не читается с телефона или отказ
         *  облака) — 28.09.2026: такие книги пропускаем, а не бросаем очередь. */
        val booksFailed: Int = 0,
        /** Сколько книг убрано с полки по метке удаления (msg6142). */
        val gone: Int = 0,
        /** Сколько книг на Диске переехало в «BookVoice — удалённое» (msg6142). */
        val moved: Int = 0,
    )

    // ---------------- Прогон ----------------

    /** Прогон. [withBooks] — заливать ли книги на Диск (0.4.87, msg7031):
     *  true у кнопки «Синхронизировать сейчас» и у прочих ручных путей, false у
     *  фонового прогона — книги это десятки мегабайт, и решать про них должен
     *  владелец, а не фон. */
    fun sync(c: Context, withBooks: Boolean = true): Result {
        if (!running.compareAndSet(false, true)) return Result(0, 0, 0, null)
        try {
            // Место выбирает владелец (см. kind/cloudFor). Выбрано облако, а вход
            // потерян — об этом и говорим: молча уходить в папку нельзя, иначе
            // человек снова читает одно, а файл уезжает в другое место.
            val cloud = cloudFor(c)
            if (cloud != null) return syncCloud(c, cloud, withBooks)
            cloudWhy(c)?.let { return finish(c, Result(0, 0, 0, it)) }
            val tree = folderFor(c)
                ?: return finish(c, Result(0, 0, 0, c.getString(R.string.sync_err_no_dir)))
            // 08.12.2026 («файл на установку»): и в папке каждый телефон пишет
            // СВОЙ файл, а чужие (и старый общий) только читает. Дальний снимок
            // пуст, если файлов ещё нет, — это первый прогон, не ошибка.
            val own = ownDocName(c)
            val remote = readFolderDocs(c, tree, own)
            val local = collect(c)
            val merged = merge(local, remote.books)
            val (got, sent) = apply(c, merged, remote.books)
            // Удаление — до записи файла и до подсчёта книг (msg6142): убранная
            // книга не должна ни уехать обратно в файл, ни остаться в плане.
            val del = unionMarks(marks(c), remote.del)
            saveMarks(c, del)
            val gone = applyMarks(c, del)
            // Пишем СВОЙ файл; книга важнее порядка, как и в облаке. [merged],
            // а не [remote.books]: свои свежие места обязаны попасть в файл.
            if (!writeDocInTree(c, tree, own, dropDead(merged, del), remote.quotes, del)) {
                return finish(c, Result(0, 0, 0, c.getString(R.string.sync_err_write)))
            }
            // Цитаты — второй блок файла (первый — книги).
            return finish(c, Result(
                got, sent, countNewQuotes(c, remote.quotes), null,
                gone = gone.size,
            ))
        } catch (e: Exception) {
            return finish(c, Result(0, 0, 0, e.message ?: c.getString(R.string.sync_err_write)))
        } finally {
            running.set(false)
        }
    }

    /** Прогон через папку приложения в облаке (msg6114). Разбор, слияние и
     *  запись — те же самые; отличается только место, где лежит файл.
     *  [withBooks] — заливать ли книги (0.4.87, msg7031): у фонового прогона
     *  false, книги уезжают только по кнопке.
     *
     *  08.12.2026 («файл на установку»): читаем ВСЕ файлы синхронизации папки
     *  (свой, чужие телефоны, старый общий), сливаем в один дальний снимок, а
     *  пишем только СВОЙ файл. [Remote.error] любого файла не рвёт прогон:
     *  пропускаем его с записью в журнал, а вот потеря входа — ошибка. */
    private fun syncCloud(c: Context, cloud: Cloud, withBooks: Boolean): Result {
        val own = ownDocName(c)
        val merged = readAllDocs(c, cloud, own)
        val remote = merged.first ?: return finish(c, Result(0, 0, 0, merged.second))
        val all = merge(collect(c), remote.books)
        val (got, sent) = apply(c, all, remote.books)
        // Удаление — до плана книг (msg6142): убранная книга не должна попасть
        // ни в заливку, ни в забор, ни обратно в файл.
        val del = unionMarks(marks(c), remote.del)
        saveMarks(c, del)
        val gone = applyMarks(c, del)
        val body = root(
            dropDead(all, del),
            unionQuotes(QuoteStore.all(c), remote.quotes),
            del,
        )
        cloud.writeDoc(c, own, body.toString())?.let { return finish(c, Result(0, 0, 0, it)) }
        Diag.log(c, "sync", "место синхронизации: ${cloud.title} (файл установки)")
        // Книги (msg6130): заливаем то, чего на Диске ещё нет. Забор книг сюда не
        // входит — он тянет десятки мегабайт и на чужом тарифе, и это решение
        // владельца, а не фоновая подробность: книги забираются кнопкой.
        var booksUp = 0
        var booksFailed = 0
        var moved = 0
        if (withBooks && booksOn(c)) {
            val plan = planBooks(c)
            val err = plan.error
            if (err != null) {
                Diag.log(c, "sync", "список книг на Диске не получен: $err")
            } else {
                val pushed = pushBooks(c, plan)
                booksUp = pushed.done
                booksFailed = pushed.failed
                if (pushed.error != null) Diag.log(c, "sync", "книга не залилась: ${pushed.error}")
            }
            if (err == null) {
                // 0.4.87 (msg7030): с Диска уносим только те книги, которые метка
                // действительно убрала с полки (см. moveDeleted).
                val (m, mvErr) = moveDeleted(c, gone)
                moved = m
                if (mvErr != null) Diag.log(c, "sync", "удалённая книга на Диске: $mvErr")
            }
        }
        return finish(c, Result(
            got, sent, remote?.quotes?.let { rq -> countNewQuotes(c, rq) } ?: 0, null,
            booksUp, booksFailed, gone.size, moved,
        ))    }

    // ---------------- Книги (msg6130) ----------------
    //
    // Места чтения уезжают файлом в несколько килобайт, книги — это сотни
    // мегабайт. Поэтому книги лежат отдельно, в папке `app:/books` на Диске, и
    // едут по своей воле: заливка — по галочке владельца (и то после того, как
    // он увидит объём), забор — только кнопкой. Сопоставление по имени файла,
    // как и у мест чтения: две разные книги с одинаковым именем сольются. Это
    // ограничение у нас уже объявлено вслух и остаётся тем же.

    /** Один перенос книг за раз: заливка и забор долгие, а запустить их могут
     *  и кнопка, и автосинхронизация. */
    private val moving = AtomicBoolean(false)

    /** Что поедет и что приедет. Считается ДО переноса: молча вывалить на Диск
     *  сотни мегабайт нельзя, владелец должен увидеть объём. */
    data class BookPlan(
        /** Книги, которых на Диске нет (или они там другого размера). */
        val up: List<BookRecord> = emptyList(),
        val upBytes: Long = 0L,
        /** Имена книг, которые лежат на Диске, а у нас их нет. */
        val down: List<String> = emptyList(),
        val downBytes: Long = 0L,
        val error: String? = null,
    )

    /** Считаем перенос: список Диска и размеры своих книг. Ничего не качаем. */
    fun planBooks(c: Context): BookPlan {
        val cloud = cloudFor(c) ?: return BookPlan(
            error = booksTrouble(c) ?: c.getString(R.string.sync_books_need_cloud)
        )
        val items = cloud.listBooks(c)
        val listErr = items.error
        if (listErr != null) return BookPlan(error = listErr)
        val remote = items.list.associateBy { it.name }
        val local = BookStore.all(c)
        // 09.12.2026 (просьба Сержа «книг куча, а на Диске две»): на Диск книга
        // уезжает под ПОНЯТНЫМ именем — автор и название из самой книги, — а не
        // «download.fb2.zip». Оба телефона выводят это имя из одних метаданных,
        // поэтому оно совпадает, и тридцать одноимённых файлов перестают быть
        // одной книгой. Старые файлы на Диске остаются на месте: книгу считаем
        // залитой, если на Диске есть файл с её прежним именем и тем же размером.
        val names = cloudNameMap(c)
        val localKeys = HashSet<String>()
        local.forEach { r -> localKeys.add(key(r.name)); names[r.uri]?.let { localKeys.add(key(it)) } }
        val up = ArrayList<BookRecord>()
        var upBytes = 0L
        // 0.4.84 (msg7013): имена, уже попавшие в план этого прогона, и жалоба
        // «этот размер уже пробовали». Две книги с одинаковым именем файла на
        // Диске неразличимы (одно имя — одна книга), поэтому раньше каждая из
        // них считалась «на Диске её нет или она другого размера», и заливка шла
        // по кругу: в журнале Сергея одна и та же книга уезжала на Диск каждые
        // несколько секунд. Теперь в план идёт первая, а про двойников и про
        // несходящийся размер пишем в журнал.
        val inPlan = HashSet<String>()
        for (rec in local) {
            // Мёртвая запись (файла за ней нет) в план не идёт: иначе прогон
            // каждый раз спотыкается об неё и говорит «не залилось».
            if (BookStore.fileGone(c, rec.uri)) {
                Diag.log(c, "sync", "книга без файла, в план не беру: ${rec.name}")
                continue
            }
            val size = sizeOf(c, rec.uri)
            val cn = names[rec.uri] ?: rec.name
            val k = key(cn)
            var there = remote[cn]
            if (there == null && cn != rec.name) {
                there = remote[rec.name]?.takeIf { size > 0 && it.size == size }
            }
            if (!inPlan.add(k)) {
                Diag.log(
                    c, "sync",
                    "двойник по имени «${rec.name}»: на Диске одно имя — остаётся первая книга"
                )
                continue
            }
            if (there == null || (size > 0 && there.size > 0 && size != there.size)) {
                val mark = "$size/${there?.size ?: -1}"
                if (there != null && alreadyStuck(k, mark)) {
                    Diag.log(
                        c, "sync",
                        "«${rec.name}»: на Диске размер ${there.size}Б, у нас ${size}Б — " +
                            "в этом запуске повторять не буду"
                    )
                    continue
                }
                Diag.log(
                    c, "sync",
                    "кладу в план «${rec.name}»: у нас ${size}Б, на Диске " +
                        (there?.let { "${it.size}Б" } ?: "нет")
                )
                if (there != null) rememberStuck(k, mark)
                up.add(rec)
                if (size > 0) upBytes += size
            }
        }
        // Книгу, удалённую у нас (метка ещё жива), обратно не забираем: на Диске
        // она лежит только до ближайшей уборки в «BookVoice — удалённое».
        val marks = marks(c)
        val seen = HashSet<String>()
        val down = items.list.filter { f ->
            if (!seen.add(f.name)) return@filter false
            if (key(f.name) in localKeys) return@filter false
            !marks.any { mk ->
                (nameOf(mk.key) == key(f.name) || key(mk.name) == key(f.name) ||
                    (mk.cn.isNotBlank() && key(mk.cn) == key(f.name))) &&
                    (mk.sz == 0L || f.size == 0L || mk.sz == f.size)
            }
        }
        var downBytes = 0L
        down.forEach { downBytes += it.size }
        setDiskNew(c, down.size)
        return BookPlan(up, upBytes, down.map { it.name }, downBytes)
    }

    /** Попытки залить книгу, у которой размер на Диске не сходится: имя →
     *  подпись «своё/чужое». Живёт в памяти процесса: за один запуск одну и ту
     *  же пару размеров второй раз не пробуем, иначе заливка идёт по кругу. */
    private val stuckUp = HashMap<String, String>()

    private fun alreadyStuck(k: String, mark: String): Boolean = stuckUp[k] == mark

    private fun rememberStuck(k: String, mark: String) {
        stuckUp[k] = mark
    }

    /** Итог заливки: сколько книг уехало, сколько не смогло и общая причина,
     *  если заливка вообще не началась (нет облака, занято). */
    class PushResult(val done: Int = 0, val failed: Int = 0, val error: String? = null)

    /** Заливаем книги на Диск. Нечитаемая книга НЕ останавливает остальные:
     *  журнал Сергея 28.09.2026 — одна запись с исчезнувшим файлом
     *  («варочная панель.pdf») держала очередь, и из тридцати с лишним книг
     *  уезжали только первые пять. Теперь такую книгу пропускаем, пишем в
     *  журнал и говорим владельцу числом. */
    fun pushBooks(c: Context, plan: BookPlan): PushResult {
        if (plan.up.isEmpty()) return PushResult()
        if (!moving.compareAndSet(false, true)) {
            return PushResult(error = c.getString(R.string.sync_books_busy))
        }
        try {
            val cloud = cloudFor(c)
                ?: return PushResult(error = booksTrouble(c) ?: c.getString(R.string.sync_books_need_cloud))
            cloud.ensureBooks(c)?.let { return PushResult(error = it) }
            // 09.12.2026: на Диск книга едет под понятным именем (автор и название),
            // то самое, по которому planBooks сверялся с папкой.
            val names = cloudNameMap(c)
            var done = 0
            var failed = 0
            for (rec in plan.up) {
                val src = uploadSource(c, rec)
                if (src == null) {
                    failed++
                    Diag.log(c, "sync", "книга не читается с телефона, пропускаю: ${rec.name}")
                    continue
                }
                val err = cloud.uploadBook(c, names[rec.uri] ?: rec.name, src.file)
                src.temp?.delete()
                if (err != null) {
                    failed++
                    Diag.log(c, "sync", "книга не залилась, пропускаю: ${rec.name}: $err")
                    continue
                }
                done++
                Diag.log(c, "sync", "книга залита на Диск: ${names[rec.uri] ?: rec.name}")
            }
            return PushResult(done, failed)
        } finally {
            moving.set(false)
        }
    }

    /** Убираем с Диска файлы удалённых книг: не стираем, а переносим в папку
     *  «BookVoice — удалённое» — владелец всегда может достать книгу обратно.
     *  Работает по меткам: файла, о котором мы ничего не знаем, не трогаем.
     *
     *  0.4.87 (msg7030): [removed] — ключи книг, которые метка ДЕЙСТВИТЕЛЬНО
     *  убрала с полки в этом прогоне. Раньше перебирались все метки, и книга,
     *  вернувшаяся на полку (скан нашёл файл заново), уезжала с Диска в
     *  «удалённое», а следующий прогон заливал её туда снова — по кругу, по
     *  двенадцать мегабайт каждые тринадцать секунд (журнал Сергея 25.09.2026). */
    private fun moveDeleted(c: Context, removed: Set<String>): Pair<Int, String?> {
        if (removed.isEmpty()) return 0 to null
        val list = marks(c).filter { it.key in removed }
        if (list.isEmpty()) return 0 to null
        val cloud = cloudFor(c)
            ?: return 0 to (booksTrouble(c) ?: c.getString(R.string.sync_books_need_cloud))
        val items = cloud.listBooks(c)
        items.error?.let { return 0 to it }
        val byName = HashMap<String, ArrayList<RemoteFile>>()
        items.list.forEach { byName.getOrPut(key(it.name)) { ArrayList() }.add(it) }
        if (byName.isEmpty()) return 0 to null
        var done = 0
        var dirReady = false
        for (m in list) {
            // 09.12.2026: файл ищем по имени, под которым книга уехала на Диск
            // (метка помнит и его, и прежнее имя файла); при старом ключе — по
            // одному лишь имени, как раньше. Размер, если известен, обязателен.
            val e = listOf(m.cn, m.name, nameOf(m.key))
                .filter { it.isNotBlank() }
                .flatMap { byName[key(it)] ?: emptyList() }
                .firstOrNull { m.sz == 0L || it.size == 0L || m.sz == it.size }
                ?: continue
            if (!dirReady) {
                val err = cloud.ensureTrash(c)
                if (err != null) return done to err
                dirReady = true
            }
            val err = cloud.moveToTrash(c, e.name)
            if (err != null) return done to err
            done++
            Diag.log(c, "sync", "книга на Диске убрана в «BookVoice — удалённое»: ${e.name}")
        }
        return done to null
    }

    /** Забираем с Диска книги, которых у нас нет. Кладём во внутреннюю папку
     *  приложения — туда же, куда качает каталог, чтобы книга сразу нашлась на
     *  полке. Места чтения и закладки подтянутся следующей синхронизацией: ключ
     *  тот же (имя файла), а записи в файле синхронизации уже лежат. */
    fun pullBooks(c: Context, plan: BookPlan): Pair<Int, String?> {
        if (plan.down.isEmpty()) return 0 to null
        if (!moving.compareAndSet(false, true)) return 0 to c.getString(R.string.sync_books_busy)
        try {
            val cloud = cloudFor(c)
                ?: return 0 to (booksTrouble(c) ?: c.getString(R.string.sync_books_need_cloud))
            val dir = File(c.filesDir, "books").apply { mkdirs() }
            // 09.12.2026: книга могла уехать на Диск под названием, а на этом
            // телефоне лежать под служебным («download.fb2.zip»). Те же мегабайты
            // вторым файлом заводим только если это правда другая книга.
            val recs = BookStore.all(c)
            val mineNames = recs.map { key(cloudBase(it)) }.toHashSet()
            var done = 0
            for (name in plan.down) {
                if (key(name) in mineNames && recs.none { key(it.name) == key(name) }) {
                    Diag.log(c, "sync", "книга «$name» у нас уже есть под другим именем — не качаю")
                    continue
                }
                val dest = File(dir, name)
                // Файл уже лежит (забрали раньше, а запись потерялась) — заводим
                // запись и идём дальше: те же мегабайты второй раз не тянем.
                if (!dest.isFile || dest.length() == 0L) {
                    val err = cloud.downloadBook(c, name, dest)
                    if (err != null) return done to c.getString(R.string.sync_books_down_fail, name, err)
                }
                BookStore.upsert(c, BookRecord(
                    uri = Uri.fromFile(dest).toString(),
                    name = dest.name,
                    addedAt = System.currentTimeMillis(),
                ))
                done++
                Diag.log(c, "sync", "книга забрана с Диска: $name")
            }
            return done to null
        } finally {
            moving.set(false)
        }
    }

    /** Откуда брать файл книги для заливки. Своя книга (file://) уходит прямо со
     *  своего места; чужая (content:// из выбранной папки) — копией в кэше: тело
     *  запроса Диска читается из файла, а из чужого потока — нельзя. */
    private class Src(val file: File, val temp: File?)

    private fun uploadSource(c: Context, rec: BookRecord): Src? {
        val uri = rec.uri.toUri()
        if (rec.uri.startsWith("file:")) {
            val own = uri.path?.let { File(it) }
            if (own != null && own.isFile) return Src(own, null)
        }
        val tmp = File(c.cacheDir, "sync_up.tmp")
        val ok = runCatching {
            c.contentResolver.openInputStream(uri)?.use { ins ->
                tmp.outputStream().use { out -> ins.copyTo(out) }
            } != null
        }.getOrDefault(false)
        if (!ok || !tmp.isFile || tmp.length() == 0L) {
            tmp.delete()
            return null
        }
        return Src(tmp, tmp)
    }

    /** Размер книги на телефоне: у своей — длина файла, у чужой — столбец SIZE.
     *  Не узнали — 0: тогда размер не сравниваем, решает имя. */
    private fun sizeOf(c: Context, uri: String): Long = runCatching {
        if (uri.startsWith("file:")) {
            File(uri.toUri().path ?: "").length()
        } else {
            c.contentResolver.query(
                uri.toUri(), arrayOf(OpenableColumns.SIZE), null, null, null,
            )?.use { cur -> if (cur.moveToFirst()) cur.getLong(0) else 0L } ?: 0L
        }
    }.getOrDefault(0L)

    // ---------------- Удаление по метке (msg6142) ----------------
    //
    // «Здесь этой книги нет» между устройствами не передаётся: у второго
    // устройства полка может быть просто не просканирована, и пустота стёрла бы
    // книги первого. Поэтому удаление едет явной меткой — «книгу с таким именем
    // удалили тогда-то». Метка убирает книгу с полки только там, где её не
    // трогали позже метки: книгу, которую на этом телефоне читали или заново
    // добавили после удаления, метка не трогает — иначе чужое удаление вырывало
    // бы книгу из-под читателя. Файл на Диске не стирается: он переезжает в
    // папку «BookVoice — удалённое».

    /** Одна метка удаления: [key] — ключ книги, по которому книги сопоставляются,
     *  [name] — как книга называлась (для лога и папки на Диске), [at] — когда
     *  её удалили. 09.12.2026: [sz] — размер файла в метке старого ключа (только
     *  имя), [cn] — имя файла в облаке, под которым книга туда уехала: по нему
     *  её ищем в папке при уборке в «удалённое». У старых меток обоих полей нет,
     *  для них поведение прежнее. */
    private data class Mark(
        val key: String,
        val name: String,
        val at: Long,
        val sz: Long = 0L,
        val cn: String = "",
    )

    /** Запомнить удаление книги. Зовёт полка в момент удаления (в том числе
     *  «Удалить всё из категории»). Метка ставится, только если синхронизация
     *  включена: без неё она никуда не поедет и только копилась бы в памяти. */
    fun recordDelete(c: Context, rec: BookRecord) {
        if (!enabled(c)) return
        val k = bookKey(c, rec)
        if (key(rec.name).isBlank()) return
        val cn = runCatching { cloudNameMap(c)[rec.uri] ?: rec.name }.getOrDefault(rec.name)
        val marks = marks(c).filterNot { it.key == k } +
            Mark(k, rec.name, System.currentTimeMillis(), sizeOf(c, rec.uri), cn)
        saveMarks(c, marks)
        Diag.log(c, "sync", "книга удалена, метка для второго устройства: ${rec.name}")
    }

    /** Метки, которые мы помним. Лежат в настройках, а не только в файле: между
     *  прогонами файл может быть недоступен (нет сети, нет папки), а удаление уже
     *  случилось и должно уехать. */
    private fun marks(c: Context): List<Mark> {
        val raw = prefs(c).getString(KEY_DEL, null) ?: return emptyList()
        return parseMarks(runCatching { JSONArray(raw) }.getOrNull())
    }

    private fun saveMarks(c: Context, list: List<Mark>) {
        val arr = JSONArray()
        list.sortedByDescending { it.at }.take(DEL_KEEP).forEach { m ->
            val o = JSONObject().put("key", m.key).put("name", m.name).put("at", m.at)
            if (m.sz > 0L) o.put("sz", m.sz)
            if (m.cn.isNotBlank()) o.put("cn", m.cn)
            arr.put(o)
        }
        prefs(c).edit { putString(KEY_DEL, arr.toString()) }
    }

    private fun parseMarks(arr: JSONArray?): List<Mark> {
        if (arr == null) return emptyList()
        val out = ArrayList<Mark>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val k = o.optString("key")
            if (k.isBlank()) continue
            out.add(Mark(
                k,
                o.optString("name").ifBlank { k },
                o.optLong("at"),
                o.optLong("sz"),
                o.optString("cn"),
            ))
        }
        return out
    }

    /** Метки двух устройств: по одной на книгу, побеждает более поздняя. */
    private fun unionMarks(a: List<Mark>, b: List<Mark>): List<Mark> {
        val byKey = LinkedHashMap<String, Mark>()
        (a + b).forEach { m ->
            val old = byKey[m.key]
            if (old == null || m.at > old.at) byKey[m.key] = m
        }
        return byKey.values.sortedByDescending { it.at }.take(DEL_KEEP)
    }

    /** Применяем метки к полке: убираем те книги, которых мы не касались позже
     *  метки. Возвращает ключи убранных книг (0.4.87, msg7030: по ним решается,
     *  что уносить с Диска, — иначе живая книга уезжала в «удалённое» и тут же
     *  заливалась обратно).
     *
     *  Почему не «все метки». Метка говорит «эту книгу удалили», но книга могла
     *  вернуться: скан папки нашёл её файл заново, или её скачали опять. Такую
     *  полка оставляет (сравнение по времени), а Диск по старой метке уносил её
     *  файл — и следующий прогон заливал его снова. В журнале Сергея это
     *  выглядело как заливка двенадцати мегабайт каждые тринадцать секунд. */
    private fun applyMarks(c: Context, marks: List<Mark>): Set<String> {
        if (marks.isEmpty()) return emptySet()
        val byKey = marks.associateBy { it.key }
        val recs = BookStore.all(c)
        val nameCounts = HashMap<String, Int>()
        recs.forEach { nameCounts.merge(key(it.name), 1) { a, b -> a + b } }
        val removed = HashSet<String>()
        for (rec in recs) {
            val nk = key(rec.name)
            // 09.12.2026: совпадение по ключу «имя#размер»; старый ключ (просто
            // имя) работает, как работал; метка другого размера принимается только
            // когда имя на полке уникально — файл обновился, книга та же.
            val m = byKey[bookKey(c, rec)]
                ?: byKey[nk]
                ?: if ((nameCounts[nk] ?: 0) == 1) marks.filter { nameOf(it.key) == nk }.maxByOrNull { it.at }
                else null
            if (m == null) continue
            if (maxOf(rec.lastOpenedAt, rec.addedAt) >= m.at) continue
            BookStore.remove(c, rec.uri)
            // Свой скачанный файл (каталог кладёт книги во внутреннюю папку)
            // убираем вместе с записью: он наш, а не владельца, и без записи он
            // был бы мусором. Файл в папке владельца не трогаем — его удаляет
            // только явное «удалить с файлом» на самом устройстве.
            if (rec.uri.startsWith("file:")) {
                val f = rec.uri.toUri().path?.let { File(it) }
                if (f != null && f.path.startsWith(c.filesDir.path)) {
                    runCatching { f.delete() }
                }
            }
            BookCache.remove(c, rec.uri.toUri())
            hideFromScan(c, rec.uri)
            // 09.12.2026: ключ метки, а не книги: по нему moveDeleted находит файл
            // на Диске (в нём ещё и облачное имя).
            removed.add(m.key)
            Diag.log(c, "sync", "книга убрана с полки по метке удаления: ${rec.name}")
        }
        return removed
    }

    /** Книга, убитая меткой, в файл не пишется: память о ней — сама метка, а
     *  запись с местом чтения только звала бы её обратно. */
    private fun dropDead(books: List<SBook>, marks: List<Mark>): List<SBook> {
        if (marks.isEmpty()) return books
        val byKey = marks.associateBy { it.key }
        return books.filter { b ->
            val m = byKey[b.key]
                ?: marks.firstOrNull {
                    nameOf(it.key) == nameOf(b.key) &&
                        (it.sz == 0L || sizeOfKey(b.key) == 0L)
                }
            m == null || b.at >= m.at
        }
    }

    /** Убранные книги прячем от авто-скана: файл-то в папке остался, и скан
     *  вернул бы книгу на полку следующей же строкой. Тот же список, что ведёт
     *  полка (KEY_HIDDEN в LibraryActivity). */
    private fun hideFromScan(c: Context, uri: String) {
        val p = prefs(c)
        val set = (p.getStringSet(KEY_HIDDEN, null) ?: emptySet()).toMutableSet()
        if (set.add(uri)) p.edit { putStringSet(KEY_HIDDEN, set) }
    }

    // ---------------- Ручной путь: файл уносим сами (msg6086) ----------------
    //
    // Для случая, когда облака на телефоне нет вовсе: файл синхронизации
    // отправляется вручную (Telegram «Избранное» или любым другим способом), а на
    // втором устройстве забирается кнопкой. Те же разбор и слияние, что и в
    // обычном прогоне, — отличается только то, откуда взялись байты.

    /** Собирает файл синхронизации во временный файл и отдаёт его наружу.
     *  null — не вышло записать. */
    fun exportFile(c: Context): File? = runCatching {
        val carried = carry(c)
        val del = unionMarks(marks(c), carried.del)
        val books = dropDead(merge(collect(c), carried.books), del)
        val quotes = unionQuotes(QuoteStore.all(c), carried.quotes)
        setCarry(c, books, quotes, del)
        File(c.cacheDir, FILE_NAME).apply {
            writeText(root(books, quotes, del).toString(), Charsets.UTF_8)
        }
    }.getOrNull()

    /** Файл, принесённый вручную. */
    fun importBytes(c: Context, bytes: ByteArray): Result {
        if (!running.compareAndSet(false, true)) return Result(0, 0, 0, null)
        try {
            val remote = parse(String(bytes, Charsets.UTF_8))
                ?: return finish(c, Result(0, 0, 0, c.getString(R.string.sync_bad_file)))
            val merged = merge(collect(c), remote.books)
            val (got, sent) = apply(c, merged, remote.books)
            // Удаление едет и ручным файлом (msg6142): метки объединяем, убранное
            // убираем, мёртвые записи в файл не пишем.
            val del = unionMarks(marks(c), remote.del)
            saveMarks(c, del)
            val gone = applyMarks(c, del)
            setCarry(c, merged, unionQuotes(QuoteStore.all(c), remote.quotes), del)
            return finish(c, Result(
                got, sent, countNewQuotes(c, remote.quotes), null, gone = gone.size,
            ))
        } catch (e: Exception) {
            return finish(c, Result(0, 0, 0, e.message ?: c.getString(R.string.sync_bad_file)))
        } finally {
            running.set(false)
        }
    }

    /** Чужие записи, которые мы помним с прошлого раза, — вместе с метками
     *  удаления: книга, удалённая на другом устройстве, не должна вернуться
     *  из ручного файла. Пустой [Content], если памяти ещё нет или она не
     *  читается. */
    private fun carry(c: Context): Content {
        val raw = prefs(c).getString(KEY_CARRY, null) ?: return Content()
        return parse(raw) ?: Content()
    }

    private fun setCarry(c: Context, books: List<SBook>, quotes: List<Quote>, del: List<Mark>) {
        prefs(c).edit { putString(KEY_CARRY, root(books, quotes, del).toString()) }
    }

    private fun finish(c: Context, r: Result): Result {
        var text = when {
            r.error != null -> r.error
            r.got == 0 && r.sent == 0 && r.booksUp == 0 && r.booksFailed == 0 && r.gone == 0 ->
                c.getString(R.string.sync_same)
            else -> c.getString(R.string.sync_counts, r.sent, r.got)
        }
        // Книги — отдельной строкой: «отправил 3, забрал 1» про места чтения, и
        // молчать о залитых книгах нельзя (владелец ждёт их появления на Диске).
        if (r.error == null && r.booksUp > 0) {
            text += " " + c.getString(R.string.sync_books_pushed, r.booksUp)
        }
        // Про незалившиеся говорим числом: книга может лежать на полке записью,
        // а файла за ней уже нет — молчать об этом нельзя.
        if (r.error == null && r.booksFailed > 0) {
            text += " " + c.getString(R.string.sync_books_failed, r.booksFailed)
        }
        // Удалённое называем вслух: книга пропала с полки не сама, а потому что
        // её удалили на другом устройстве (msg6142).
        if (r.error == null && r.gone > 0) {
            text += " " + c.getString(R.string.sync_gone, r.gone)
        }
        if (r.error == null && r.moved > 0) {
            text += " " + c.getString(R.string.sync_moved, r.moved)
        }
        prefs(c).edit {
                putLong(KEY_LAST_AT, System.currentTimeMillis())
                .putString(KEY_LAST_RESULT, text)
            }
        Diag.log(c, "sync", "синхронизация: $text")
        return r
    }

    // ---------------- Своё состояние ----------------

    /** Запись книги в файле синхронизации. От [BookRecord] берём только то, что
     *  едет между устройствами: место, статус, избранное, закладки. */
    private data class SBook(
        val key: String,
        val title: String? = null,
        val author: String? = null,
        val status: Int = BookRecord.STATUS_NEW,
        val chapter: Int = 0,
        val sentence: Int = 0,
        val readPct: Int = 0,
        val favorite: Boolean = false,
        /** Свежесть: когда книгу в последний раз читали на этом устройстве. */
        val at: Long = 0L,
        val bm: List<Bm> = emptyList(),
    )

    private data class Bm(val ch: Int, val s: Int, val t: String)

    private fun key(name: String): String = name.trim().lowercase(Locale.ROOT)

    // ——— КЛЮЧ КНИГИ С РАЗМЕРОМ (09.12.2026, жалоба Сержа «на Диске две книги,
    // а у меня куча») ———
    //
    // Половина книг, скачанных из каталога старыми версиями, лежит на диске под
    // служебным именем флибусты — «download.fb2.zip» или «download.epub». По
    // прежнему ключу (только имя) тридцать с лишним РАЗНЫХ книг сливались в
    // одну: на Диск уезжал один файл, а место чтения одной книги перезаписывало
    // места всех остальных. Теперь книга опознаётся по «имя#размер»: у разных
    // файлов он разный даже при одинаковом имени, а у одного и того же файла на
    // двух устройствах — одинаковый. Записи со старым ключом (без «#») читаются
    // по-прежнему: если имя на полке уникально, старый ключ считается тем же
    // самым книжным адресом, а если не уникально — старая запись игнорируется,
    // гадать, чьё это место, нельзя.

    private val SZ_KEY = Regex("^(.*)#(\\d+)$")

    /** Ключ книги: имя файла и его размер. */
    private fun bookKey(c: Context, rec: BookRecord): String =
        key(rec.name) + "#" + sizeOf(c, rec.uri)

    /** Имя файла из ключа — без хвоста с размером. */
    private fun nameOf(k: String): String = SZ_KEY.matchEntire(k)?.groupValues?.get(1) ?: k

    /** Размер из ключа; 0 — ключ старого образца или размер не узнать. */
    private fun sizeOfKey(k: String): Long = SZ_KEY.matchEntire(k)?.groupValues?.get(2)?.toLongOrNull() ?: 0L

    /** Имя книги в облачной папке: «Автор — Название.расширение» — по нему
     *  человек на Диске видит книги, а не «download.fb2.zip». Берётся из тех же
     *  метаданных, что показывает полка, поэтому на всех устройствах одинаково.
     *  Название неизвестно (txt без описания) — остаётся имя файла: прежние
     *  записи не разъезжаются. */
    private fun cloudBase(rec: BookRecord): String {
        val ext = rec.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val t = rec.displayTitle.trim().let {
            if (ext.isNotEmpty() && it.lowercase(Locale.ROOT).endsWith(".$ext"))
                it.dropLast(ext.length + 1).trim() else it
        }
        val a = rec.author?.trim().orEmpty()
        if (t.isBlank() && a.isBlank()) return rec.name
        val core = DownloadStore.safeName(if (a.isBlank()) t else "$a — $t")
        return if (ext.isEmpty()) core else "$core.$ext"
    }

    /** Имена всех полочных книг в облаке: uri → имя файла. Разным книгам с
     *  одинаковым названием добавляем размер — иначе они слиплись бы и на Диске. */
    private fun cloudNameMap(c: Context): Map<String, String> {
        val recs = BookStore.all(c)
        val groups = LinkedHashMap<String, MutableList<BookRecord>>()
        recs.forEach { groups.getOrPut(cloudBase(it)) { ArrayList() }.add(it) }
        val out = HashMap<String, String>()
        for ((base, group) in groups) {
            if (group.size == 1) {
                out[group[0].uri] = base
                continue
            }
            val sizes = group.map { sizeOf(c, it.uri) }.distinct()
            if (sizes.size == 1) {
                // одно имя и один размер — это один и тот же файл, два адреса не нужны
                group.forEach { out[it.uri] = base }
                continue
            }
            val ext = base.substringAfterLast('.', "")
            val stem = if (ext.isNotEmpty()) base.removeSuffix(".$ext") else base
            group.forEach {
                val s = sizeOf(c, it.uri)
                out[it.uri] = if (ext.isEmpty()) "$stem ($s)" else "$stem ($s).$ext"
            }
        }
        return out
    }

    private fun collect(c: Context): List<SBook> = BookStore.all(c).map { rec ->
        SBook(
            key = bookKey(c, rec),
            title = rec.title,
            author = rec.author,
            status = rec.status,
            chapter = rec.chapter,
            sentence = rec.sentence,
            readPct = rec.readPct,
            favorite = rec.favorite,
            at = rec.lastOpenedAt,
            bm = readBm(c, rec.uri),
        )
    }

    private fun readBm(c: Context, uri: String): List<Bm> {
        val raw = prefs(c).getString("bookmarks_$uri", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Bm(o.optInt("ch"), o.optInt("s"), o.optString("t"))
            }
        }.getOrDefault(emptyList())
    }

    /** Закладки — объединение по месту (глава + предложение): имя закладки у
     *  каждой стороны своё, терять ничьё не даём. */
    private fun unionBm(a: List<Bm>, b: List<Bm>): List<Bm> {
        val out = LinkedHashMap<Long, Bm>()
        (a + b).forEach { out.putIfAbsent(it.ch.toLong() * 1_000_000L + it.s, it) }
        return out.values.sortedWith(compareBy({ it.ch }, { it.s }))
    }

    /** Какая из двух записей свежее. Книга, которую читали (at > 0), всегда
     *  старше книги, которую только добавили в полку (at == 0): иначе скан папки
     *  на втором устройстве затирал бы настоящее место нулём. При равенстве
     *  оставляем своё — чужое всё равно уедет в файл без изменений. */
    private fun better(a: SBook, b: SBook): SBook {
        if (a.at > 0L && b.at == 0L) return a
        if (b.at > 0L && a.at == 0L) return b
        if (a.at != b.at) return if (a.at > b.at) a else b
        return a
    }

    private fun merge(local: List<SBook>, remote: List<SBook>): List<SBook> {
        val out = LinkedHashMap<String, SBook>()
        local.forEach { out[it.key] = it }
        remote.forEach { r ->
            val l = out[r.key]
            out[r.key] = if (l == null) r
            else better(l, r).copy(bm = unionBm(l.bm, r.bm))
        }
        // 09.12.2026: старая запись «по одному имени» гасится, как только рядом
        // появилась новая «имя#размер» того же файла: держать оба места одной
        // книги нельзя, а старое ещё и путает чужие одноимённые книги.
        val sized = out.keys.mapNotNull { SZ_KEY.matchEntire(it) }.map { it.groupValues[1] }.toHashSet()
        if (sized.isEmpty()) return out.values.toList()
        return out.filterKeys { k -> SZ_KEY.matchEntire(k) != null || nameOf(k) !in sized }.values.toList()
    }

    /** Применяем чужое поверх своего и считаем, что поехало в обе стороны.
     *  Книгу, которой у нас нет, не заводим: запись без файла на полке бесполезна
     *  (и мы таких уже лечили, msg3202). Место такой книги остаётся в файле и
     *  доедет, когда книга появится. */
    private fun apply(c: Context, merged: List<SBook>, remote: List<SBook>): Pair<Int, Int> {
        val remoteByKey = remote.associateBy { it.key }
        val recs = BookStore.all(c)
        val byKey = HashMap<String, BookRecord>()
        val byName = HashMap<String, ArrayList<BookRecord>>()
        recs.forEach { r ->
            byKey[bookKey(c, r)] = r
            byName.getOrPut(key(r.name)) { ArrayList() }.add(r)
        }
        var got = 0
        var sent = 0
        for (m in merged) {
            // 09.12.2026: точное совпадение «имя#размер», а рядом запас для записей
            // СТАРОГО образца (ключ — одно имя): если такое имя на полке одно, это
            // та же книга, и её место принимаем; если их несколько — не угадываем,
            // иначе чужое место прилетит не в ту книгу.
            val rec = byKey[m.key]
                ?: byName[nameOf(m.key)]?.singleOrNull()
                ?: continue
            val r = remoteByKey[m.key]
                ?: remoteByKey.values.singleOrNull { nameOf(it.key) == nameOf(m.key) }
            val ls = collectOne(c, rec)
            if (r == null) {
                sent++
                continue
            }
            val win = better(ls, r)
            if (win === r) {
                if (!samePlace(ls, r)) {
                    BookStore.upsert(c, rec.copy(
                        status = r.status, chapter = r.chapter,
                        sentence = r.sentence, readPct = r.readPct, favorite = r.favorite,
                    ))
                    got++
                }
            } else if (!samePlace(ls, r)) {
                sent++
            }
            // Закладки — всегда объединением: у каждой стороны свои.
            val union = unionBm(ls.bm, r.bm)
            if (union.size != ls.bm.size) writeBm(c, rec.uri, union)
        }
        return got to sent
    }

    private fun collectOne(c: Context, rec: BookRecord) = SBook(
        key = bookKey(c, rec),
        title = rec.title,
        author = rec.author,
        status = rec.status,
        chapter = rec.chapter,
        sentence = rec.sentence,
        readPct = rec.readPct,
        favorite = rec.favorite,
        at = rec.lastOpenedAt,
        bm = readBm(c, rec.uri),
    )

    private fun samePlace(a: SBook, b: SBook): Boolean =
        a.chapter == b.chapter && a.sentence == b.sentence &&
            a.status == b.status && a.readPct == b.readPct && a.favorite == b.favorite

    private fun writeBm(c: Context, uri: String, list: List<Bm>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("ch", it.ch).put("s", it.s).put("t", it.t)) }
        prefs(c).edit { putString("bookmarks_$uri", arr.toString()) }
    }

    private fun countNewQuotes(c: Context, remote: List<Quote>): Int {
        val have = QuoteStore.all(c).map { it.id }.toHashSet()
        return remote.count { it.id !in have }
    }

    // ---------------- Файл ----------------

    /** Разобранный файл синхронизации: книги, цитаты и метки удаления. */
    private data class Content(
        val books: List<SBook> = emptyList(),
        val quotes: List<Quote> = emptyList(),
        val del: List<Mark> = emptyList(),
    )

    /** Дальний снимок из ВСЕХ файлов синхронизации облачной папки (08.12.2026,
     *  «файл на установку»). Свой файл читается первым: ошибка на нём — потеря
     *  входа, прогон прекращается с причиной (как раньше на общем файле).
     *  Чужие файлы: не прочитался или не разобрался — журнал и дальше; список
     *  папки недоступен — запасной чит старого общего файла, поведение как до
     *  правки. Пустой облачной папке соответствует пустой Content — это не
     *  ошибка. Возвращает (снимок или null, фатальная причина). */
    private fun readAllDocs(c: Context, cloud: Cloud, own: String): Pair<Content?, String?> {
        val fold = fun(a: Content?, b: Content): Content {
            if (a == null) return b
            return Content(
                merge(a.books, b.books),
                unionQuotes(a.quotes, b.quotes),
                unionMarks(a.del, b.del),
            )
        }
        val mine = cloud.readDoc(c, own)
        if (mine.error != null) return null to mine.error
        var acc: Content? = mine.body?.let { parse(it) }
        val docs = cloud.listDocs(c)
        if (docs.error != null) {
            // Список папки недоступен — остаёмся на старом общем файле: читаем
            // его (свой уже прочитан), пишем тоже своё — молчаливой порчи нет.
            Diag.log(c, "sync", "список файлов синхронизации не получен: ${docs.error}")
            val legacy = cloud.read(c)
            if (legacy.error != null) return null to legacy.error
            legacy.body?.let { parse(it) }?.let { acc = fold(acc, it) }
            return (acc ?: Content()) to null
        }
        var peers = 0
        for (f in docs.list) {
            val name = f.name
            if (name == own || !isSyncDoc(name)) continue
            val r = cloud.readDoc(c, name)
            if (r.error != null) {
                Diag.log(c, "sync", "файл $name не прочитался: ${r.error}")
                continue
            }
            val ct = r.body?.let { parse(it) }
            if (ct == null) {
                if (r.body != null) Diag.log(c, "sync", "файл $name не похож на наш — пропущен")
                continue
            }
            acc = fold(acc, ct)
            peers++
        }
        if (peers > 0) Diag.log(c, "sync", "сведено файлов установок: ${peers + 1}")
        return (acc ?: Content()) to null
    }

    private fun parse(text: String): Content? = runCatching {
        val o = JSONObject(text)
        if (o.optString("kind") != KIND) return@runCatching null
        Content(
            parseBooks(o.optJSONArray("books")),
            parseQuotes(o.optJSONArray("quotes")),
            parseMarks(o.optJSONArray("del")),
        )
    }.getOrNull()

    private fun parseBooks(arr: JSONArray?): List<SBook> {
        if (arr == null) return emptyList()
        val books = ArrayList<SBook>()
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            val bm = ArrayList<Bm>()
            b.optJSONArray("bm")?.let { ba ->
                for (j in 0 until ba.length()) {
                    val bo = ba.getJSONObject(j)
                    bm.add(Bm(bo.optInt("ch"), bo.optInt("s"), bo.optString("t")))
                }
            }
            val k = b.optString("key")
            if (k.isBlank()) continue
            books.add(SBook(
                key = k,
                title = b.optString("title").ifBlank { null },
                author = b.optString("author").ifBlank { null },
                status = b.optInt("status"),
                chapter = b.optInt("chapter"),
                sentence = b.optInt("sentence"),
                readPct = b.optInt("readPct"),
                favorite = b.optBoolean("favorite"),
                at = b.optLong("at"),
                bm = bm,
            ))
        }
        return books
    }

    private fun parseQuotes(arr: JSONArray?): List<Quote> {
        if (arr == null) return emptyList()
        val quotes = ArrayList<Quote>()
        for (i in 0 until arr.length()) {
            runCatching { quotes.add(Quote.fromJson(arr.getJSONObject(i))) }
        }
        return quotes
    }

    /** Цитаты — объединение по id: чужую не теряем, свою не отдаём дважды. */
    private fun unionQuotes(local: List<Quote>, remote: List<Quote>): List<Quote> {
        val byId = LinkedHashMap<String, Quote>()
        local.forEach { byId[it.id] = it }
        remote.forEach { byId.putIfAbsent(it.id, it) }
        return byId.values.toList()
    }

    /** Пишем объединение: свои книги + чужие (в том числе те, которых у нас нет) +
     *  цитаты, объединённые по id. «файл на установку» (08.12.2026): [books] —
     *  УЖЕ слиток локального и дальнего, иначе свежие местные места пропали бы
     *  из своего файла. */
    private fun writeDocInTree(
        c: Context, tree: Uri, name: String, books: List<SBook>, quotes: List<Quote>, del: List<Mark>,
    ): Boolean {
        val merged = root(books, unionQuotes(QuoteStore.all(c), quotes), del)
        return writeFile(c, tree, name, merged.toString().toByteArray(Charsets.UTF_8))
    }

    /** Дальний снимок из ВСЕХ файлов синхронизации папки SAF (08.12.2026,
     *  «файл на установку»). Свой читаем первым, потом старый общий (если он
     *  ещё есть — с него однажды переезжают данные) и чужие пофайловые.
     *  Список не читается — работаем только своим файлом плюс общий: хуже не
     *  становится, молчаливой порчи нет. */
    private fun readFolderDocs(c: Context, tree: Uri, own: String): Content {
        val fold = fun(a: Content, b: Content): Content = Content(
            merge(a.books, b.books),
            unionQuotes(a.quotes, b.quotes),
            unionMarks(a.del, b.del),
        )
        var acc = readDocInTree(c, tree, own)?.let { parse(it) } ?: Content()
        val names = listDocsInTree(c, tree)
        if (names == null) {
            readDocInTree(c, tree, FILE_NAME)?.let { parse(it) }?.let { acc = fold(acc, it) }
            return acc
        }
        for (n in names) {
            if (n == own || !isSyncDoc(n)) continue
            val ct = readDocInTree(c, tree, n)?.let { parse(it) } ?: continue
            acc = fold(acc, ct)
        }
        return acc
    }

    private fun readDocInTree(c: Context, tree: Uri, name: String): String? = runCatching {
        val doc = findFile(c, tree, name) ?: return@runCatching null
        c.contentResolver.openInputStream(doc)?.use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrNull()

    /** Имена файлов синхронизации в папке; null — список не получен. */
    private fun listDocsInTree(c: Context, tree: Uri): List<String>? = runCatching {
        val treeDoc = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc)
        val out = ArrayList<String>()
        c.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { cur ->
            while (cur.moveToNext()) {
                val n = cur.getString(0) ?: continue
                if (isSyncDoc(n)) out.add(n)
            }
        }
        out
    }.getOrNull()

    private fun writeFile(
        c: Context, tree: Uri, name: String, bytes: ByteArray,
    ): Boolean = runCatching {
        val existing = findFile(c, tree, name)
        val doc = existing ?: DocumentsContract.createDocument(
            // 08.12.2026 (ловушка, найденная на эмуляторе): createDocument не
            // принимает TREE-uri — провайдер отвечает «Invalid URI». Родителем
            // должен быть DOCUMENT того же дерева. Раньше этот путь срабатывал
            // только когда файл уже существовал (открывался по найденному
            // документу), а САМОЕ СОЗДАНИЕ в новой падке молча падало.
            c.contentResolver,
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
            "application/json", name,
        )
        doc ?: return@runCatching false
        // "wt" — запись с обнулением. Не всякий провайдер его понимает, поэтому
        // при отказе пробуем обычный "w"; без обнуления в файле остались бы
        // хвосты прежнего, более длинного содержимого.
        val ok = runCatching {
            c.contentResolver.openOutputStream(doc, "wt")?.use { it.write(bytes) }
        }.isSuccess
        if (!ok) {
            c.contentResolver.openOutputStream(doc, "w")?.use { it.write(bytes) }
        }
        true
    }.getOrDefault(false)

    private fun findFile(c: Context, tree: Uri, name: String): Uri? = runCatching {
        val treeDoc = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc)
        c.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            ),
            null, null, null,
        )?.use { cur ->
            while (cur.moveToNext()) {
                if (cur.getString(1) == name) {
                    return@use DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0))
                }
            }
            null
        }
    }.getOrNull()

    /** Содержимое файла синхронизации. Одно и то же и для облачной папки, и для
     *  файла, который уносят руками (msg6086). */
    private fun root(books: List<SBook>, quotes: List<Quote>, del: List<Mark>): JSONObject = JSONObject().apply {
        put("app", "BookVoice")
        put("kind", KIND)
        put("version", VERSION)
        put("device", deviceName())
        put("updatedAt", System.currentTimeMillis())
        put("books", JSONArray().apply {
            books.forEach { b ->
                put(JSONObject().apply {
                    put("key", b.key)
                    b.title?.let { put("title", it) }
                    b.author?.let { put("author", it) }
                    put("status", b.status)
                    put("chapter", b.chapter)
                    put("sentence", b.sentence)
                    put("readPct", b.readPct)
                    put("favorite", b.favorite)
                    put("at", b.at)
                    put("bm", JSONArray().apply {
                        b.bm.forEach { m ->
                            put(JSONObject().put("ch", m.ch).put("s", m.s).put("t", m.t))
                        }
                    })
                })
            }
        })
        put("quotes", JSONArray().apply { quotes.forEach { put(it.toJson()) } })
        // Метки удаления (msg6142) — третий блок. Пустой список не пишем: у тех,
        // кто удалением ещё не пользовался, файл остаётся прежним.
        if (del.isNotEmpty()) {
            put("del", JSONArray().apply {
                del.forEach { m ->
                    val o = JSONObject().put("key", m.key).put("name", m.name).put("at", m.at)
                    if (m.sz > 0L) o.put("sz", m.sz)
                    if (m.cn.isNotBlank()) o.put("cn", m.cn)
                    put(o)
                }
            })
        }
    }

    private fun deviceName(): String =
        runCatching { "${Build.MANUFACTURER} ${Build.MODEL}".trim() }.getOrDefault("Android")
}
