package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Синхронизация между устройствами: каждый экземпляр пишет свой файл и читает
 * данные остальных устройств. Переносятся МЕСТА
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
 * Публикуем собственные изменения, чтобы одновременные записи не затирали
 * друг друга. Старый общий файл читаем при каждом прогоне для совместимости.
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

    /** Что мы знаем о других устройствах (msg6086). Нужно ручному пути: файл
     *  собирается из своей полки, а чужая книга в полку не заводится — без этой
     *  памяти она потерялась бы при отправке файла обратно. */
    private const val KEY_CARRY = "sync_carry"

    /** Имя файла в облачной папке. Видно владельцу в проводнике/Диске — по нему
     *  он понимает, что синхронизация живая. */
    const val FILE_NAME = "BookVoice_sync.json"

    private const val KIND = "bvsync"
    private const val VERSION = 1

    // ---------------- Облако: Гугл или Яндекс ----------------
    //
    // Файл синхронизации и книги лежат в папке приложения облака. Способы разные
    // (у Яндекса — REST Диска, у Гугла — Drive API), а работа одна и та же,
    // поэтому оба приводятся к одному виду [Cloud]: прогон не знает, чьё облако.

    /** Одна книга в облаке. */
    private class RemoteFile(val name: String, val size: Long)

    /** Содержимое папки книг. */
    private class RemoteList(val list: List<RemoteFile> = emptyList(), val error: String? = null)

    /** Папка приложения в облаке — всё, что нужно прогону. */
    private interface Cloud {
        /** Чьё облако — для журнала. */
        val title: String

        fun openDocuments(c: Context): SyncDocuments
        fun listBooks(c: Context): RemoteList
        fun ensureBooks(c: Context): String?
        fun ensureTrash(c: Context): String?
        fun uploadBook(c: Context, name: String, src: File): String?
        fun downloadBook(c: Context, name: String, dest: File): String?
        fun moveToTrash(c: Context, name: String): String?
    }

    private object YandexCloud : Cloud {
        override val title = "Яндекс"
        override fun openDocuments(c: Context) = YandexDisk.openSyncDocuments(c)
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
        override fun openDocuments(c: Context) = GoogleDrive.openSyncDocuments(c)
        override fun listBooks(c: Context) = GoogleDrive.listBooks(c).let {
            RemoteList(it.list.map { e -> RemoteFile(e.name, e.size) }, it.error)
        }
        override fun ensureBooks(c: Context) = GoogleDrive.ensureBooks(c)
        override fun ensureTrash(c: Context) = GoogleDrive.ensureTrash(c)
        override fun uploadBook(c: Context, name: String, src: File) = GoogleDrive.uploadBook(c, name, src)
        override fun downloadBook(c: Context, name: String, dest: File) = GoogleDrive.downloadBook(c, name, dest)
        override fun moveToTrash(c: Context, name: String) = GoogleDrive.moveToTrash(c, name)
    }

    // Место синхронизации выбирает владелец: Google, Яндекс или папка. Раньше
    // приложение решало само (Гугл, если вход есть, иначе Яндекс, иначе папка), и
    // в подсказках при этом оставался «Яндекс.Диск» — человек читал одно, а файл
    // уезжал в другое место (разбор 28.09.2026).

    /** Выбранное место. null — владелец ещё не выбирал (старые настройки). */
    fun chosen(c: Context): String? =
        prefs(c).getString(KEY_CLOUD, null)?.takeIf { it.isNotBlank() }

    fun setChosen(c: Context, kind: String) {
        prefs(c).edit { putString(KEY_CLOUD, kind) }
    }

    /** Каким местом работаем: выбор владельца, а пока его нет — по входам
     *  (Google, иначе Яндекс, иначе папка). Догадку НЕ запоминаем: иначе она
     *  застыла бы и потом мешала человеку войти в другое облако. */
    fun kind(c: Context): String = chosen(c) ?: when {
        GoogleDrive.connected(c) -> CLOUD_GOOGLE
        YandexDisk.connected(c) -> CLOUD_YANDEX
        else -> CLOUD_FOLDER
    }

    /** Подключено ли выбранное место: облако — по входу, папка — по выбору папки. */
    fun ready(c: Context): Boolean = when (kind(c)) {
        CLOUD_GOOGLE -> GoogleDrive.connected(c)
        CLOUD_YANDEX -> YandexDisk.connected(c)
        else -> folderFor(c) != null
    }

    /** Чьё облако подключено к работе; null — работать через облако нельзя (место
     *  не выбрано, выбран Яндекс без входа, папка и т. п.). */
    private fun cloudFor(c: Context): Cloud? = when (kind(c)) {
        CLOUD_GOOGLE -> if (GoogleDrive.connected(c)) GoogleCloud else null
        CLOUD_YANDEX -> if (YandexDisk.connected(c)) YandexCloud else null
        else -> null
    }

    /** Почему выбранное облако не работает. null — работает. */
    private fun cloudWhy(c: Context): String? = when (kind(c)) {
        CLOUD_GOOGLE -> if (GoogleDrive.connected(c)) null
        else c.getString(R.string.sync_cloud_lost, c.getString(R.string.google_title))
        CLOUD_YANDEX -> if (YandexDisk.connected(c)) null
        else c.getString(R.string.sync_cloud_lost, c.getString(R.string.yandex_title))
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

    /** Ключ: выбранное место синхронизации (google, yandex, folder). */
    private const val KEY_CLOUD = "sync_cloud"

    /** Один прогон за раз: автосинхронизация может позваться и с полки, и из
     *  читалки почти одновременно. */
    private val running = AtomicBoolean(false)

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ON, false)


    fun dirUri(c: Context): Uri? =
        prefs(c).getString(KEY_DIR, null)?.toUri()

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
    @Synchronized
    fun auto(c: Context) {
        if (!enabled(c) || running.get()) return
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
        if (!running.compareAndSet(false, true)) return busy(c)
        try {
            val cloud = cloudFor(c)
            if (cloud != null) return syncCloud(c, cloud, withBooks)
            cloudWhy(c)?.let { return finish(c, Result(0, 0, 0, it)) }
            val tree = folderFor(c)
                ?: return finish(c, Result(0, 0, 0, c.getString(R.string.sync_err_no_dir)))
            val folderId = if (DocumentsContract.isDocumentUri(c, tree)) DocumentsContract.getDocumentId(tree)
                else DocumentsContract.getTreeDocumentId(tree)
            val treeDoc = DocumentsContract.buildDocumentUriUsingTree(
                tree, folderId,
            )
            return finish(c, syncProgress(c, folderDocuments(c, treeDoc)).result)
        } catch (e: SyncDocumentException) {
            return finish(c, Result(0, 0, 0, e.message))
        } catch (e: Exception) {
            Diag.log(c, "sync", "ошибка синхронизации: ${e.javaClass.simpleName}")
            return finish(c, Result(0, 0, 0, c.getString(R.string.sync_err_access)))
        } finally {
            running.set(false)
        }
    }

    private fun busy(c: Context) = Result(0, 0, 0, c.getString(R.string.sync_busy))

    /** Работа с файлами книг остаётся ручной, независимо от переноса прогресса. */
    private fun syncCloud(c: Context, cloud: Cloud, withBooks: Boolean): Result {
        val applied = syncProgress(c, cloud.openDocuments(c))
        if (applied.result.error != null) return finish(c, applied.result)
        Diag.log(c, "sync", "место синхронизации: ${cloud.title}")
        var result = applied.result
        if (withBooks && booksOn(c)) {
            val plan = planBooks(c)
            if (plan.error != null) return finish(c, result.copy(error = plan.error))
            val pushed = pushBooks(c, plan)
            result = result.copy(booksUp = pushed.done, booksFailed = pushed.failed)
            pushed.error?.let { return finish(c, result.copy(error = it)) }
            val (moved, error) = moveDeleted(c, applied.removed)
            result = result.copy(moved = moved, error = error)
        }
        return finish(c, result)
    }

    private class Applied(val result: Result, val removed: Set<String>)

    private fun syncProgress(c: Context, storage: SyncDocuments): Applied {
        val name = deviceDocument(c)
        val documents = storage.list().sortedWith(compareBy({ it.name }, { it.id }))
        val ownDocument = documents.firstOrNull { it.name == name }
        var own = Content()
        var peers = Content()
        for (document in documents) {
            val content = parse(storage.read(document))
                ?: throw SyncDocumentException(c.getString(R.string.sync_bad_file))
            if (document == ownDocument) own = content else peers = mergeContent(peers, content)
        }

        val local = localContent(c)
        val outbound = publication(local, own, peers)
        val applied = applyContent(c, mergeContent(own, peers))
        if (outbound == own) return applied
        return try {
            storage.write(name, ownDocument, root(outbound).toString())
            applied
        } catch (e: SyncDocumentException) {
            Applied(applied.result.copy(error = e.message), applied.removed)
        }
    }

    /** Идентификатор установки не копируется системой на другой телефон. */
    @Synchronized
    private fun deviceDocument(c: Context): String {
        val file = File(c.noBackupFilesDir, "sync-installation")
        val saved = if (file.isFile) file.readText() else ""
        if (isSyncDocument(saved) && saved != FILE_NAME) return saved
        val name = "${SYNC_DOCUMENT_PREFIX}_${UUID.randomUUID().toString().replace("-", "")}.json"
        file.writeAtomically { it.write(name) }
        return name
    }

    private fun localContent(c: Context) = Content(collect(c), QuoteStore.all(c), marks(c))

    private fun mergeContent(a: Content, b: Content) = Content(
        merge(a.books, b.books), unionQuotes(a.quotes, b.quotes), unionMarks(a.del, b.del),
    )

    /** Не дублируем чужие данные. Ранее опубликованная запись остаётся в своём
     *  файле, даже если другая установка независимо опубликовала такую же. */
    private fun publication(local: Content, own: Content, peers: Content): Content {
        val peerBooks = peers.books.associateBy { it.key }
        val books = local.books.mapNotNull { book ->
            val peer = peerBooks[book.key] ?: return@mapNotNull book
            val places = peer.bm.mapTo(HashSet()) { it.place }
            val additions = book.bm.filter { it.place !in places }
            if (readingOrder.compare(book, peer) > 0) book.copy(bm = additions)
            else if (additions.isEmpty()) null
            else peer.copy(bm = additions)
        }
        val peerIds = peers.quotes.mapTo(HashSet()) { it.id }
        val peerMarks = peers.del.associateBy { it.key }
        val new = Content(books, local.quotes.filter { it.id !in peerIds },
            local.del.filter { it.at > (peerMarks[it.key]?.at ?: 0L) })
        val published = mergeContent(own, new)
        return published.copy(books = dropDead(published.books, unionMarks(published.del, peers.del)))
    }

    private fun applyContent(c: Context, remote: Content): Applied {
        val del = mergeMarks(c, remote.del)
        val active = dropDead(remote.books, del)
        val (got, sent) = applyBooks(c, active)
        val removed = applyMarks(c, del)
        val quotes = checkNotNull(QuoteStore.addNew(c, remote.quotes))
        return Applied(Result(got, sent, quotes, null, gone = removed.size), removed)
    }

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
        val files = items.list.filter { isBookFilename(it.name) }
        val remote = files.associateBy { key(it.name) }
        val local = BookStore.all(c)
        val localKeys = local.map { key(it.name) }.toHashSet()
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
            if (!isBookFilename(rec.name)) continue
            val k = key(rec.name)
            // Мёртвая запись (файла за ней нет) в план не идёт: иначе прогон
            // каждый раз спотыкается об неё и говорит «не залилось».
            if (BookStore.fileGone(c, rec.uri)) {
                Diag.log(c, "sync", "книга без файла, в план не беру: ${rec.name}")
                continue
            }
            val size = sizeOf(c, rec.uri)
            val there = remote[k]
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
        val gone = marks(c).map { it.key }.toHashSet()
        val down = files.filter { key(it.name) !in localKeys && key(it.name) !in gone }
        var downBytes = 0L
        down.forEach { downBytes += it.size }
        setDiskNew(c, down.size)
        return BookPlan(up, upBytes, down.map { it.name }, downBytes)
    }

    /** Попытки залить книгу, у которой размер на Диске не сходится: имя →
     *  подпись «своё/чужое». Живёт в памяти процесса: за один запуск одну и ту
     *  же пару размеров второй раз не пробуем, иначе заливка идёт по кругу. */
    private val stuckUp = ConcurrentHashMap<String, String>()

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
            var done = 0
            var failed = 0
            for (rec in plan.up) {
                if (!isBookFilename(rec.name)) {
                    failed++
                    continue
                }
                val src = uploadSource(c, rec)
                if (src == null) {
                    failed++
                    Diag.log(c, "sync", "книга не читается с телефона, пропускаю: ${rec.name}")
                    continue
                }
                val err = try {
                    cloud.uploadBook(c, rec.name, src.file)
                } finally {
                    src.temp?.delete()
                }
                if (err != null) {
                    failed++
                    Diag.log(c, "sync", "книга не залилась, пропускаю: ${rec.name}: $err")
                    continue
                }
                done++
                Diag.log(c, "sync", "книга залита на Диск: ${rec.name}")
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
        val onDisk = items.list.filter { isBookFilename(it.name) }.associateBy { key(it.name) }
        if (onDisk.isEmpty()) return 0 to null
        var done = 0
        var dirReady = false
        for (m in list) {
            val e = onDisk[m.key] ?: continue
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
        if (plan.down.any { !isBookFilename(it) }) return 0 to c.getString(R.string.sync_invalid_book_name)
        if (!moving.compareAndSet(false, true)) return 0 to c.getString(R.string.sync_books_busy)
        var done = 0
        try {
            val cloud = cloudFor(c)
                ?: return 0 to (booksTrouble(c) ?: c.getString(R.string.sync_books_need_cloud))
            val dir = File(c.filesDir, "books").apply { mkdirs() }
            val realDir = File(c.filesDir.canonicalFile, "books")
            if (!dir.isDirectory || dir.canonicalFile != realDir) return done to c.getString(R.string.sync_err_access)
            for (name in plan.down) {
                val dest = File(dir, name)
                if (dest.canonicalFile != File(realDir, name) || (dest.exists() && !dest.isFile)) {
                    return done to c.getString(R.string.sync_invalid_book_name)
                }
                // Файл уже лежит (забрали раньше, а запись потерялась) — заводим
                // запись и идём дальше: те же мегабайты второй раз не тянем.
                if (!dest.isFile || dest.length() == 0L) {
                    val pending = File.createTempFile(".bookvoice-", ".pending", dir)
                    try {
                        val err = cloud.downloadBook(c, name, pending)
                        if (err != null) return done to c.getString(R.string.sync_books_down_fail, name, err)
                        if (pending.length() == 0L) return done to c.getString(R.string.sync_err_access)
                        Os.link(pending.path, dest.path)
                    } finally {
                        pending.delete()
                    }
                }
                val record = BookRecord(
                    uri = Uri.fromFile(dest).toString(),
                    name = dest.name,
                    addedAt = System.currentTimeMillis(),
                )
                if (BookStore.addNew(c, listOf(record)) == 0 && BookStore.byUri(c, record.uri) == null) {
                    return done to c.getString(R.string.sync_err_access)
                }
                done++
                Diag.log(c, "sync", "книга забрана с Диска: $name")
            }
            return done to null
        } catch (e: Exception) {
            Diag.log(c, "sync", "ошибка загрузки книги: ${e.javaClass.simpleName}")
            return done to c.getString(R.string.sync_err_access)
        } finally {
            moving.set(false)
        }
    }

    private fun isBookFilename(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.none {
            it == '/' || it == '\\' || it.isISOControl()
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

    /** Одна метка удаления: [key] — имя файла, по которому книги сопоставляются,
     *  [name] — как книга называлась (для лога и папки на Диске), [at] — когда
     *  её удалили. */
    private data class Mark(val key: String, val name: String, val at: Long)

    /** Запомнить удаление книги. Зовёт полка в момент удаления (в том числе
     *  «Удалить всё из категории»). Метка ставится, только если синхронизация
     *  включена: без неё она никуда не поедет и только копилась бы в памяти. */
    fun recordDelete(c: Context, name: String) {
        if (!enabled(c)) return
        val k = key(name)
        if (k.isBlank()) return
        mergeMarks(c, listOf(Mark(k, name, System.currentTimeMillis())))
        Diag.log(c, "sync", "книга удалена, метка для второго устройства: $name")
    }

    /** Метки, которые мы помним. Лежат в настройках, а не только в файле: между
     *  прогонами файл может быть недоступен (нет сети, нет папки), а удаление уже
     *  случилось и должно уехать. */
    private fun marks(c: Context): List<Mark> {
        val raw = prefs(c).getString(KEY_DEL, null) ?: return emptyList()
        return runCatching { parseMarks(JSONArray(raw)) }.getOrDefault(emptyList())
    }

    private fun saveMarks(c: Context, list: List<Mark>) {
        val arr = JSONArray()
        list.sortedByDescending { it.at }.take(DEL_KEEP).forEach { m ->
            arr.put(JSONObject().put("key", m.key).put("name", m.name).put("at", m.at))
        }
        prefs(c).edit { putString(KEY_DEL, arr.toString()) }
    }

    private fun parseMarks(arr: JSONArray?): List<Mark> {
        if (arr == null) return emptyList()
        val out = ArrayList<Mark>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val k = key(o.getString("key"))
            require(k.isNotBlank())
            out.add(Mark(k, o.optString("name").ifBlank { k }, o.getLong("at")))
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

    @Synchronized
    private fun mergeMarks(c: Context, incoming: List<Mark>): List<Mark> {
        val local = marks(c)
        val merged = unionMarks(local, incoming)
        if (merged != local) saveMarks(c, merged)
        return merged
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
        val records = checkNotNull(BookStore.removeMatching(c) { record ->
            val mark = byKey[key(record.name)]
            mark != null && maxOf(record.lastOpenedAt, record.addedAt) < mark.at
        })
        val booksDir = File(c.filesDir, "books")
        val realRoot = File(c.filesDir.canonicalFile, "books")
        return records.mapTo(HashSet()) { record ->
            val uri = record.uri.toUri()
            if (uri.scheme == "file") {
                runCatching {
                    val file = uri.path?.let(::File) ?: return@runCatching
                    val prefix = booksDir.absolutePath + File.separator
                    if (!file.absolutePath.startsWith(prefix)) return@runCatching
                    val relative = file.absolutePath.removePrefix(prefix)
                    if (relative.split(File.separatorChar).any { it.isEmpty() || it == "." || it == ".." }) {
                        return@runCatching
                    }
                    if (file.canonicalFile == File(realRoot, relative) && file.isFile) file.delete()
                }
            }
            BookCache.remove(c, uri)
            BookDelete.hideFromScan(c, record.uri)
            Diag.log(c, "sync", "книга убрана с полки по метке удаления: ${record.name}")
            key(record.name)
        }
    }

    /** Книга, убитая меткой, в файл не пишется: память о ней — сама метка, а
     *  запись с местом чтения только звала бы её обратно. */
    private fun dropDead(books: List<SBook>, marks: List<Mark>): List<SBook> {
        if (marks.isEmpty()) return books
        val byKey = marks.associateBy { it.key }
        return books.filter { b ->
            val m = byKey[b.key] ?: return@filter true
            b.at >= m.at
        }
    }

    // ---------------- Ручной путь: файл уносим сами (msg6086) ----------------
    //
    // Для случая, когда облака на телефоне нет вовсе: файл синхронизации
    // отправляется вручную (Telegram «Избранное» или любым другим способом), а на
    // втором устройстве забирается кнопкой. Те же разбор и слияние, что и в
    // обычном прогоне, — отличается только то, откуда взялись байты.

    /** Собирает файл синхронизации во временный файл и отдаёт его наружу.
     *  null — не вышло записать. */
    fun exportFile(c: Context): File? {
        if (!running.compareAndSet(false, true)) return null
        try {
            val carried = carry(c)
            val del = unionMarks(marks(c), carried.del)
            val books = dropDead(merge(collect(c), carried.books), del)
            val quotes = unionQuotes(QuoteStore.all(c), carried.quotes)
            val content = Content(books, quotes, del)
            return File(c.cacheDir, FILE_NAME).apply {
                writeAtomically { it.write(root(content).toString()) }
            }
        } catch (_: Exception) {
            return null
        } finally {
            running.set(false)
        }
    }

    /** Последовательный импорт файлов с разных устройств сохраняет чужие записи. */
    fun importBytes(c: Context, bytes: ByteArray): Result {
        if (!running.compareAndSet(false, true)) return busy(c)
        try {
            val remote = parse(String(bytes, Charsets.UTF_8))
                ?: return finish(c, Result(0, 0, 0, c.getString(R.string.sync_bad_file)))
            val carried = carry(c)
            val applied = applyContent(c, Content(
                merge(remote.books, carried.books),
                unionQuotes(remote.quotes, carried.quotes),
                unionMarks(remote.del, carried.del),
            ))
            val imported = mergeContent(localContent(c), mergeContent(remote, carried))
            val retained = imported.copy(books = dropDead(imported.books, imported.del))
            if (retained != carried) {
                prefs(c).edit { putString(KEY_CARRY, root(retained).toString()) }
            }
            return finish(c, applied.result)
        } catch (e: Exception) {
            Diag.log(c, "sync", "ошибка импорта: ${e.javaClass.simpleName}")
            return finish(c, Result(0, 0, 0, c.getString(R.string.sync_err_access)))
        } finally {
            running.set(false)
        }
    }

    private fun carry(c: Context): Content =
        prefs(c).getString(KEY_CARRY, null)?.let(::parse) ?: Content()

    private fun finish(c: Context, r: Result): Result {
        var text = when {
            r.error != null -> r.error
            r.got == 0 && r.sent == 0 && r.booksUp == 0 && r.booksFailed == 0 && r.gone == 0 ->
                c.getString(R.string.sync_same)
            else -> c.getString(R.string.sync_counts, r.sent, r.got)
        }
        if (r.error == null && r.quotes > 0) {
            text += " " + c.getString(R.string.sync_quotes_received, r.quotes)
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
            putString(KEY_LAST_RESULT, text)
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
        val bm: List<Bookmark> = emptyList(),
    )

    private fun key(name: String): String = name.trim().lowercase(Locale.ROOT)

    private fun collect(c: Context): List<SBook> = BookStore.all(c).map { rec ->
        SBook(
            key = key(rec.name),
            title = rec.title,
            author = rec.author,
            status = rec.status,
            chapter = rec.chapter,
            sentence = rec.sentence,
            readPct = rec.readPct,
            favorite = rec.favorite,
            at = rec.lastOpenedAt,
            bm = BookmarkStore.read(c, rec.uri),
        )
    }

    /** Для совпавших часов одинаковый порядок на каждом устройстве. */
    private val readingOrder = compareBy<SBook>({ it.at }, { it.chapter }, { it.sentence },
        { it.readPct }, { it.status }, { it.favorite })

    private fun merge(local: List<SBook>, remote: List<SBook>): List<SBook> {
        val out = LinkedHashMap<String, SBook>()
        (local + remote).forEach { r ->
            val l = out[r.key]
            if (l == null) {
                out[r.key] = r
                return@forEach
            }
            val newest = maxOf(l, r, readingOrder)
            out[r.key] = newest.copy(
                title = newest.title ?: l.title ?: r.title,
                author = newest.author ?: l.author ?: r.author,
                bm = BookmarkStore.union(l.bm, r.bm).sortedWith(compareBy({ it.chapter }, { it.sentence })),
            )
        }
        return out.values.toList()
    }

    /** Применяем чужое поверх своего и считаем, что поехало в обе стороны.
     *  Книгу, которой у нас нет, не заводим: запись без файла на полке бесполезна
     *  (и мы таких уже лечили, msg3202). Место такой книги остаётся в файле и
     *  доедет, когда книга появится. */
    private fun applyBooks(c: Context, remote: List<SBook>): Pair<Int, Int> {
        val byName = remote.associateBy { it.key }
        val bookmarks = HashMap<String, List<Bookmark>>()
        var got = 0
        var sent = 0
        check(BookStore.updateRecords(c) { local ->
            val names = HashSet<String>()
            local.map { record ->
                val name = key(record.name)
                if (!names.add(name)) return@map record
                val incoming = byName[name]
                if (incoming == null) {
                    sent++
                    return@map record
                }
                if (incoming.bm.isNotEmpty()) bookmarks[record.uri] = incoming.bm
                val position = SBook(key = name, status = record.status,
                    chapter = record.chapter, sentence = record.sentence, readPct = record.readPct,
                    favorite = record.favorite, at = record.lastOpenedAt)
                val newer = readingOrder.compare(incoming, position) > 0
                val different = record.chapter != incoming.chapter || record.sentence != incoming.sentence ||
                    record.status != incoming.status || record.readPct != incoming.readPct ||
                    record.favorite != incoming.favorite
                if (different && newer) got++
                if (different && !newer) sent++
                if (newer) record.copy(
                    status = incoming.status,
                    chapter = incoming.chapter,
                    sentence = incoming.sentence,
                    readPct = incoming.readPct,
                    favorite = incoming.favorite,
                    lastOpenedAt = incoming.at,
                ) else record
            }
        })
        BookmarkStore.merge(c, bookmarks)
        return got to sent
    }

    // ---------------- Файл ----------------

    /** Разобранный файл синхронизации: книги, цитаты и метки удаления. */
    private data class Content(
        val books: List<SBook> = emptyList(),
        val quotes: List<Quote> = emptyList(),
        val del: List<Mark> = emptyList(),
    )

    private fun parse(text: String): Content? = runCatching {
        val o = JSONObject(text)
        if (o.optString("kind") != KIND || (o.has("version") && o.getInt("version") != VERSION)) {
            return@runCatching null
        }
        val quotes = if (o.has("quotes")) o.getJSONArray("quotes") else JSONArray()
        Content(
            parseBooks(o.getJSONArray("books")),
            List(quotes.length()) { Quote.fromJson(quotes.getJSONObject(it)) },
            parseMarks(if (o.has("del")) o.getJSONArray("del") else null),
        )
    }.getOrNull()

    private fun parseBooks(arr: JSONArray): List<SBook> = List(arr.length()) { i ->
        val book = arr.getJSONObject(i)
        val name = book.getString("key")
        require(name.isNotBlank())
        SBook(
            key = key(name),
            title = book.optString("title").ifBlank { null },
            author = book.optString("author").ifBlank { null },
            status = book.optInt("status"),
            chapter = book.optInt("chapter"),
            sentence = book.optInt("sentence"),
            readPct = book.optInt("readPct"),
            favorite = book.optBoolean("favorite"),
            at = book.optLong("at"),
            bm = if (book.has("bm")) BookmarkStore.decode(book.getJSONArray("bm")) else emptyList(),
        )
    }

    /** Цитаты — объединение по id: чужую не теряем, свою не отдаём дважды. */
    private fun unionQuotes(local: List<Quote>, remote: List<Quote>): List<Quote> {
        val byId = LinkedHashMap<String, Quote>()
        local.forEach { byId[it.id] = it }
        remote.forEach { byId.putIfAbsent(it.id, it) }
        return byId.values.toList()
    }

    /** Один формат для фоновой синхронизации и ручного переноса. */
    private fun root(content: Content): JSONObject = JSONObject().apply {
        put("app", "BookVoice")
        put("kind", KIND)
        put("version", VERSION)
        put("device", deviceName())
        put("updatedAt", System.currentTimeMillis())
        put("books", JSONArray().apply {
            content.books.forEach { b ->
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
                    put("bm", BookmarkStore.encode(b.bm))
                })
            }
        })
        put("quotes", JSONArray().apply { content.quotes.forEach { put(it.toJson()) } })
        // Метки удаления (msg6142) — третий блок. Пустой список не пишем: у тех,
        // кто удалением ещё не пользовался, файл остаётся прежним.
        if (content.del.isNotEmpty()) {
            put("del", JSONArray().apply {
                content.del.forEach { m ->
                    put(JSONObject().put("key", m.key).put("name", m.name).put("at", m.at))
                }
            })
        }
    }

    private fun deviceName(): String =
        runCatching { "${Build.MANUFACTURER} ${Build.MODEL}".trim() }.getOrDefault("Android")

    private fun folderDocuments(c: Context, tree: Uri): SyncDocuments = object : SyncDocuments {
        private val resolver = c.contentResolver

        override fun list(): List<SyncDocument> {
            val docId = DocumentsContract.getDocumentId(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cursor = resolver.query(children, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ), null, null, null)
            return checkNotNull(cursor).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val name = rows.getString(1)
                        if (name != null && isSyncDocument(name) &&
                            rows.getString(2) != DocumentsContract.Document.MIME_TYPE_DIR
                        ) add(SyncDocument(name, rows.getString(0)))
                    }
                }
            }
        }

        override fun read(document: SyncDocument): String =
            resolver.openInputStream(uri(document))?.use { it.reader(Charsets.UTF_8).readText() }
                ?: throw SyncDocumentException(c.getString(R.string.sync_err_read))

        override fun write(name: String, existing: SyncDocument?, text: String) {
            val doc = if (existing == null) {
                DocumentsContract.createDocument(resolver, tree, "application/json", name)
                    ?: throw SyncDocumentException(c.getString(R.string.sync_err_write))
            } else uri(existing)
            try {
                val stream = if (existing == null) resolver.openOutputStream(doc)
                    else resolver.openOutputStream(doc, "wt")
                checkNotNull(stream).bufferedWriter(Charsets.UTF_8).use { it.write(text) }
            } catch (_: Exception) {
                if (existing == null) runCatching { DocumentsContract.deleteDocument(resolver, doc) }
                throw SyncDocumentException(c.getString(R.string.sync_err_write))
            }
        }

        private fun uri(document: SyncDocument): Uri =
            DocumentsContract.buildDocumentUriUsingTree(tree, document.id)
    }
}
