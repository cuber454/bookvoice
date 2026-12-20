package com.cuber.bookvoice

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import androidx.core.content.edit
import androidx.core.net.toUri

/**
 * Удаление книги: стереть файл на диске и убрать запись с полки.
 *
 * 07.10.2026: код вынесен из `LibraryActivity` (там он и был написан, msg1351 и
 * msg5947), потому что тот же вопрос понадобился ЧИТАЛКЕ: книга дочитана до
 * конца — «удалить или оставить». Держать две копии удаления нельзя: разошлись
 * бы, и одна из них однажды стёрла бы файл, оставив запись-сироту (или наоборот
 * — книгу, которая вернётся на полку следующим сканом папки).
 *
 * Полка (`LibraryActivity`) осталась тонкой прослойкой: её методы
 * `removeBook`/`hideFromScan`/`treeResolver`/`diskPathOf` просто зовут отсюда.
 */
internal object BookDelete {

    /** Спрятанные от авто-скана адреса записей (ключи живут в настройках
     *  «reader», как и были). */
    const val KEY_HIDDEN = "hidden_uris"

    /** msg1347: спрятанные от скана файлы по реальному пути (удалены под
     *  file://-адресом, а скан встречает их как content://-документы). */
    const val KEY_HIDDEN_PATHS = "hidden_paths"

    private fun prefs(c: Context) = c.getSharedPreferences("reader", Context.MODE_PRIVATE)

    /** Папка книг, сопоставленная с реальным каталогом на диске. */
    class TreePaths(val dir: File, val treeDocId: String)

    /** Чем кончилось удаление: [removed] — запись ушла с полки, [fileGone] — файла
     *  на диске больше нет, [fileWasMissing] — файла НЕ БЫЛО УЖЕ ДО удаления
     *  (запись пережила свой файл). Различать обязательно: удаление с файлом может
     *  и не получиться, и тогда книгу не трогаем вовсе (12.10.2026, решение
     *  Сержа). */
    class Outcome(
        val removed: Boolean,
        val fileGone: Boolean,
        val fileWasMissing: Boolean = false,
    )

    /** Ядро удаления (msg1351, msg5947): стереть файл, если [withFiles], и убрать
     *  запись с полки. Без тостов и озвучки — их зовёт вызывающий: одиночное
     *  удаление говорит про одну книгу, очистка категории — про пачку одним
     *  итогом.
     *
     *  ПРАВИЛО (12.10.2026, решение Сержа: «если книга не удаляется — пускай она
     *  будет на полке; я лучше в проводник зайду, удалю её, потом полка скажет,
     *  что книги нету, и запись удалит сама»). Файл в папке книг стереть не
     *  вышло — книгу НЕ убираем совсем: ни записи, ни метки. Она остаётся на
     *  полке, а скан снимет запись сам, когда файла не станет. Прежде такую
     *  книгу убирали с полки и прятали от скана — у Сержа так накопилось 17
     *  файлов, которые лежат в папке, а полка их не показывает.
     *
     *  ПОПРАВКА 19.11.2026 (жалоба Сержа: «не могу удалить книгу из библиотеки —
     *  файла уже нету, файловые менеджеры её не видят, а программа видит и
     *  выдаёт ошибку»). Правило выше — про файл, который ЛЕЖИТ. Если файла уже
     *  нет, стирать нечего, и «файл стереть не удалось» — неправда: держать такую
     *  запись на полке незачем, она навсегда остаётся мёртвой строкой. Поэтому
     *  перед отказом спрашиваем [BookStore.fileGone] (единственное место, где
     *  решается «файла правда нет»): файла нет — убираем запись с полки и говорим
     *  об этом.
     *
     *  [withFiles] = false — файл оставляют НАМЕРЕННО: тогда книгу убираем, но
     *  прячем её от скана (и запись, и путь), иначе автоскан вернёт её на полку
     *  следующей же строкой, и «очистка» окажется пустой. */
    fun book(context: Context, rec: BookRecord, withFiles: Boolean): Outcome {
        var deleted = false
        val uri = runCatching { rec.uri.toUri() }.getOrNull()
        val tp = treeResolver(context)
        if (withFiles && uri != null && uri.scheme == "file") {
            deleted = try {
                uri.path?.let { File(it).delete() } ?: false
            } catch (_: Exception) {
                false
            }
        }
        if (withFiles && !deleted && uri != null && uri.scheme == "content") {
            if (tp != null) {
                val p = diskPathOf(rec.uri, tp)
                if (p != null) {
                    deleted = try { File(p).delete() } catch (_: Exception) { false }
                }
            }
            if (!deleted) {
                deleted = try {
                    DocumentsContract.deleteDocument(context.contentResolver, uri)
                } catch (_: Exception) {
                    false
                }
            }
        }
        val path = tp?.let { diskPathOf(rec.uri, it) }
        // ФАЙЛА УЖЕ НЕТ (19.11.2026, см. шапку [book]): стирать нечего, и держать
        // запись нельзя — она осталась бы мёртвой строкой навсегда.
        val missing = if (withFiles && !deleted) fileMissingNow(context, rec.uri, uri, path) else false
        val fileWasMissing = missing == true
        if (fileWasMissing) {
            Diag.log(context, "lib", "удаление ${rec.name}: файла на месте уже нет — убираю запись с полки")
        }
        // Файл в ПАПКЕ КНИГ не стёрся — не трогаем книгу вовсе: пусть остаётся на
        // полке (см. правило выше), а файл человек уберёт проводником. Вне папки
        // книг так рассудить нельзя — там бывает копия в памяти приложения, до
        // которой проводником не добраться: запись убираем, как раньше.
        if (withFiles && !deleted && !fileWasMissing &&
            (insideBooks(path, tp) || insideTree(rec.uri, treeDocId(context)))
        ) {
            // Строка в журнал, чтобы по следующему разбору сразу было видно, ЧТО
            // мы решили про файл (жалоба Сержа 19.11.2026: «всё равно не
            // исправилось» — без этой строки причина решения не видна).
            Diag.log(
                context, "lib",
                "удаление ${rec.name}: отказано — файл стереть не вышло, а проверка говорит " +
                    "«файл на месте» (uri=${uri?.scheme ?: "?"}, путь=${path ?: "не сопоставлен"}, " +
                    "проверка=${when (missing) { true -> "нет файла"; false -> "файл есть"; null -> "не знаю" }})"
            )
            return Outcome(removed = false, fileGone = false)
        }
        // Убираем саму запись и её близнеца-дубль (другой адрес того же файла),
        // чтобы после удаления файла не осталось записи-сироты.
        // 06.12.2026 (из правки участника): записи снимаем ОДНИМ проходом и одним
        // сохранением полки. Раньше близнецы снимались по одному, и каждое
        // снимание переписывало весь файл: при обрыве между ними полка оставалась
        // в промежуточном состоянии.
        val twins = ArrayList<String>()
        tp?.let { tree ->
            // Близнецы ищутся по ИНДЕКСУ «путь → адреса», а не перебором всего
            // реестра на каждую снимаемую книгу (19.12.2026, замер на 2296 книгах
            // при выбранной папке): прежний обход — это 2296 × 5018 вызовов
            // diskPathOf, ~11,5 млн склеек ключа и ~1,4 ГБ мусора за одну операцию,
            // 19,7 секунды главной нитки («Skipped 1179 кадров») и почти верный
            // «App isn't responding» на слабом телефоне.
            if (path != null) {
                pathIndex(context, tree)?.get(path)?.forEach { if (it != rec.uri) twins.add(it) }
            }
        }
        val removed = BookStore.removeAll(context, twins + rec.uri)
        if (removed.none { it.uri == rec.uri }) {
            // Записи уже не было — значит и «удалил» сказать нельзя.
            Diag.log(context, "lib", "удаление ${rec.name}: записи на полке уже не было")
            return Outcome(removed = false, fileGone = deleted || fileWasMissing, fileWasMissing = fileWasMissing)
        }
        // Синхронизация (msg6142): «здесь книги нет» само по себе между
        // устройствами не едет — оставляем метку удаления, по ней книга уйдёт с
        // полки второго устройства. Синхронизация выключена — метка не ставится.
        SyncStore.recordDelete(context, rec)
        // 16.12.2026 (просьба Сержа): полка запоминает, что книгу убрали, чтобы
        // докачка серии не вернула прочитанное молча. Пишется и при «убрать с
        // полки», и при удалении с файлом — разница в признаке файла.
        RemovedLog.add(context, rec, withFiles)
        // msg3081+: разобранный кэш книги больше не нужен — книги на полке нет
        // (при withFiles = false файл остаётся, но запись тоже уходит).
        removed.forEach { runCatching { BookCache.remove(context, it.uri.toUri()) } }
        // 06.12.2026: опустевшие папки (автор, серия) убираем сразу — иначе после
        // каждой удалённой книги в папке книг копятся пустые папки.
        val dirsGone = deleteEmptyParents(context, tp, path)
        if (dirsGone > 0) {
            Diag.log(context, "lib", "удаление ${rec.name}: заодно убрал пустых папок — $dirsGone")
        }
        // Прятать от скана можно только то, что осталось НАМЕРЕННО: скан нашёл бы
        // файл заново — и по своему адресу, и по адресу убранного близнеца.
        if (!withFiles) {
            // Метку ставим ОДНИМ разом (18.12.2026): на каждой книге отдельная
            // перезапись всего файла настроек.
            hideManyFromScan(context, twins + rec.uri)
            if (path != null) hidePathFromScan(context, path)
        }
        return Outcome(removed = true, fileGone = deleted || fileWasMissing, fileWasMissing = fileWasMissing)
    }

    /** Есть ли файл книги на месте: true — файла нет, false — есть, null — «не
     *  знаю» (нет доступа к чужой папке; тогда книгу НЕ трогаем, иначе потеряли бы
     *  место чтения, закладки и цитаты).
     *
     *  Почему не только [BookStore.fileGone] (19.11.2026). После пробы 300 Серж
     *  сказал, что удаление всё равно отказывает, то есть проверка ответила «файл
     *  есть». Реестровая проверка смотрит ПОТОК и любую незнакомую ошибку считает
     *  «не знаю». Здесь три пробы по очереди, от самой точной: реальный путь на
     *  диске (когда есть «Доступ ко всем файлам»), затем попытка ОТКРЫТЬ документ
     *  (честные `FileNotFoundException` и `IllegalArgumentException` = документа
     *  нет), и только потом правило реестра. */
    private fun fileMissingNow(context: Context, uriStr: String, uri: Uri?, path: String?): Boolean? {
        // 1. Путь на диске точнее всего — но судить по нему можно, только когда
        //    файлы чужих папок нам видны вообще.
        if (path != null && (uri?.scheme == "file" || AllFiles.granted(context))) {
            return !File(path).exists()
        }
        if (uri == null || uri.scheme != "content") return null
        // 2. Пробуем открыть сам документ.
        val byOpen: Boolean? = try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            if (pfd == null) {
                null
            } else {
                runCatching { pfd.close() }
                false
            }
        } catch (_: java.io.FileNotFoundException) {
            true
        } catch (_: IllegalArgumentException) {
            Diag.log(
                context, "lib",
                "проверка файла книги: провайдер не знает такого документа — считаю, что файла нет"
            )
            true
        } catch (_: SecurityException) {
            null
        } catch (e: Exception) {
            Diag.log(
                context, "lib",
                "проверка файла книги: ${e.javaClass.simpleName} — ответ «не знаю»"
            )
            null
        }
        // 3. Не вышло — общее правило реестра.
        return byOpen ?: BookStore.fileGone(context, uriStr)
    }

    /** Лежит ли файл внутри выбранной папки книг: только там «удалю проводником»
     *  выполнимо, и только там мы вправе оставить книгу на полке. */
    private fun insideBooks(path: String?, tp: TreePaths?): Boolean {
        if (path == null || tp == null) return false
        val dir = runCatching { tp.dir.canonicalPath }.getOrNull() ?: return false
        return path == dir || path.startsWith(dir + File.separator)
    }

    /** То же самое, но ПО АДРЕСУ, без «Доступа ко всем файлам» (07.11.2026,
     *  жалоба тестера «удаление не происходит, книга остаётся»). Сопоставлять
     *  папку с диском для этого не нужно: номер дерева виден прямо в адресе.
     *  Без этой проверки на телефоне без полного доступа к файлам файл не
     *  стирался, а запись всё равно снималась — и скан возвращал книгу на полку,
     *  как будто удаление не сработало. */
    private fun insideTree(uriStr: String?, treeDocId: String?): Boolean {
        if (uriStr == null || treeDocId == null) return false
        val u = runCatching { uriStr.toUri() }.getOrNull() ?: return false
        if (u.scheme != "content") return false
        val doc = runCatching { DocumentsContract.getDocumentId(u) }.getOrNull() ?: return false
        return doc == treeDocId || doc.startsWith("$treeDocId/")
    }

    /** Номер дерева выбранной папки книг — без требования полного доступа. */
    fun treeDocId(context: Context): String? {
        val treeStr = prefs(context).getString(LibraryActivity.KEY_TREE, null) ?: return null
        val tree = runCatching { treeStr.toUri() }.getOrNull() ?: return null
        return runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
    }

    /** Спрятать uri от авто-скана папки: запись удалена или склеена, но сам
     *  файл остаётся в папке — без скрытия скан вернул бы его строкой. */
    @Synchronized
    fun hideFromScan(context: Context, uriStr: String) {
        if (deferDepth > 0) {
            pendingHidden.add(uriStr)
            return
        }
        hideManyFromScan(context, listOf(uriStr))
    }

    /** Спрять от авто-скана СРАЗУ несколько адресов (18.12.2026, жалоба тестера
     *  «полка падает» на пяти тысячах книг). Прежний поштучный вызов на каждую
     *  склеенную запись перечитывал множество и ПЕРЕПИСЫВАЛ весь файл настроек:
     *  при сотнях дублей это сотни записей на главной нитке, а при тысячах —
     *  гарантированный «App isn't responding». Одна правка prefs вместо N. */
    @Synchronized
    fun hideManyFromScan(context: Context, uris: Collection<String>): Int {
        if (uris.isEmpty()) return 0
        if (deferDepth > 0) {
            // Внутри пачки (см. [batch]): метки копятся и уходят в настройки одним
            // разом. Иначе «очистить вкладку» на сотнях книг — это сотни перезаписей
            // файла настроек на главной нитке (19.12.2026).
            val before = pendingHidden.size
            pendingHidden.addAll(uris)
            return pendingHidden.size - before
        }
        val p = prefs(context)
        val cur = p.getStringSet(KEY_HIDDEN, null) ?: emptySet()
        val set = cur.toMutableSet()
        var added = 0
        for (u in uris) if (set.add(u)) added++
        if (added > 0) {
            p.edit { putStringSet(KEY_HIDDEN, set) }
        }
        return added
    }

    /** Счётчик вложенности пачки и накопленные метки скрытия: адреса и пути. */
    private var deferDepth = 0
    private val pendingHidden = LinkedHashSet<String>()
    private val pendingPaths = LinkedHashSet<String>()

    /** Удаление пачкой: реестр, метки скана и память убранного пишутся ОДИН раз на
     *  весь цикл (19.12.2026, замер на 5008 записях: «убрать серию» из 67 книг делала
     *  67 перезаписей настроек и 67 открытий журнала, откуда «Skipped 88 frames» при
     *  одном сохранении реестра). Вложения работают: счётчик, а не флаг. */
    fun <T> batch(context: Context, block: () -> T): T {
        synchronized(this) { deferDepth++ }
        try {
            return block()
        } finally {
            val flush = synchronized(this) {
                deferDepth--
                pathIdx = null
                pathIdxFrom = null
                if (deferDepth > 0) null
                else (
                    ArrayList(pendingHidden).also { pendingHidden.clear() } to
                        ArrayList(pendingPaths).also { pendingPaths.clear() }
                    )
            }
            if (flush != null) {
                if (flush.first.isNotEmpty()) hideManyFromScan(context, flush.first)
                if (flush.second.isNotEmpty()) hideManyPathsFromScan(context, flush.second)
            }
        }
    }

    /** СНЯТЬ uri с метки «не возвращать при скане» (вкладка «Файлы»,
     *  19.11.2026): человек дошёл до файла руками — значит, он ему нужен, и
     *  прежняя отметка не должна больше прятать книгу с полки. */
    @Synchronized
    fun unhideFromScan(context: Context, uriStr: String) {
        val p = prefs(context)
        val set = (p.getStringSet(KEY_HIDDEN, null) ?: emptySet()).toMutableSet()
        if (set.remove(uriStr)) {
            p.edit { putStringSet(KEY_HIDDEN, set) }
        }
    }

    /** То же для пути файла: запись могла быть под одним адресом, а менеджер
     *  показывает файл по реальному пути. */
    @Synchronized
    fun unhidePathFromScan(context: Context, path: String) {
        val p = prefs(context)
        val set = (p.getStringSet(KEY_HIDDEN_PATHS, null) ?: emptySet()).toMutableSet()
        if (set.remove(path)) {
            p.edit { putStringSet(KEY_HIDDEN_PATHS, set) }
        }
    }

    /** Спрятать от авто-скана сам файл (по реальному пути на диске): пригодится,
     *  когда запись могла быть под одним адресом, а скан встречает файл под
     *  другим (content://-документ вместо удалённой file://-записи). */
    @Synchronized
    private fun hidePathFromScan(context: Context, path: String) {
        if (deferDepth > 0) {
            // Внутри пачки (см. [batch]) путь копится вместе с адресами (19.12.2026,
            // замер на 5012 книгах при выбранной папке): прежний поштучный вызов на
            // КАЖДУЮ книгу читал множество с копированием и переписывал весь файл
            // настроек, раздувшийся до 2 МБ, — 20 секунд главной нитки там, где без
            // папки было 1,8 мс на книгу.
            pendingPaths.add(path)
            return
        }
        hideManyPathsFromScan(context, listOf(path))
    }

    /** То же самое пачкой: одна правка настроек на всё множество путей. */
    @Synchronized
    private fun hideManyPathsFromScan(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val p = prefs(context)
        val set = (p.getStringSet(KEY_HIDDEN_PATHS, null) ?: emptySet()).toMutableSet()
        var added = 0
        for (s in paths) if (set.add(s)) added++
        if (added > 0) {
            p.edit { putStringSet(KEY_HIDDEN_PATHS, set) }
        }
    }

    /**
     * Удалить папку со всем содержимым, не заходя по символическим ссылкам
     * (06.12.2026, из правки участника).
     *
     * `File.deleteRecursively()` идёт по ссылке как по обычной папке: если в
     * папке книг окажется ссылка, ведущая наружу (так делают некоторые
     * проводники и распаковщики), удаление снесло бы файлы ЗА её пределами.
     * Здесь у каждой записи спрашиваем тип через `Os.lstat`: ссылка — удаляем
     * саму ссылку, а не то, на что она указывает.
     */
    fun deleteLocalTree(file: File): Boolean {
        val isDir = try {
            android.system.OsConstants.S_ISDIR(android.system.Os.lstat(file.path).st_mode)
        } catch (_: Exception) {
            false
        }
        if (!isDir) return file.delete()
        val children = file.listFiles() ?: return false
        var deleted = true
        for (child in children) {
            // Не `&&`: удаляем всё, что можем, и честно возвращаем «что-то не
            // вышло», если хоть один файл не поддался.
            deleted = deleteLocalTree(child) && deleted
        }
        return deleted && file.delete()
    }

    /**
     * Убрать опустевшие папки после удаления книги (06.12.2026, просьба Сержа:
     * «чтобы папки, из которых файлы удалили, сами чистились»).
     *
     * Идём от папки удалённого файла вверх: пустая — удаляем и поднимаемся на
     * уровень выше (папка автора опустела — уходит и папка серии). Останавливаемся
     * на папке книг: её саму не трогаем НИКОГДА, иначе человек потеряет выбор
     * папки и всю полку.
     *
     * Чего не делаем: не выходим за пределы папки книг (сверяем канонические
     * пути), не трогаем папку со скрытыми файлами (по `.nomedia` система
     * понимает, что папка не для медиа), не ходим по символическим ссылкам
     * (см. [deleteLocalTree]) и не судим по «не знаю»: если список детей не
     * получен, папку оставляем.
     *
     * Возвращает, сколько папок убрано — для журнала и для разовой уборки.
     */
    fun deleteEmptyParents(context: Context, tp: TreePaths?, fromPath: String?): Int {
        if (fromPath == null || tp == null) return 0
        val root = runCatching { tp.dir.canonicalFile }.getOrNull() ?: return 0
        var removed = 0
        var dir = File(fromPath).absoluteFile.parentFile
        while (dir != null) {
            val canon = runCatching { dir.canonicalFile }.getOrNull() ?: break
            if (canon.path == root.path) break
            if (!canon.path.startsWith(root.path + File.separator)) break
            if (!canon.isDirectory) {
                dir = canon.parentFile
                continue
            }
            if (!isEmptyDir(canon)) break
            if (!deleteLocalTree(canon)) break
            Diag.log(context, "lib", "убрал опустевшую папку: ${canon.path}")
            removed++
            dir = canon.parentFile
        }
        return removed
    }

    /** Папка пуста: нет ни файлов, ни подпапок, ни скрытых записей. */
    private fun isEmptyDir(d: File): Boolean {
        val kids = try {
            d.listFiles()
        } catch (_: Exception) {
            null
        } ?: return false
        return kids.isEmpty()
    }

    /**
     * Разовая уборка пустых папок (пункт меню «Убрать пустые папки»): обойти
     * дерево [root] снизу вверх и убрать всё пустое. Возвращает число убранных.
     *
     * Идём рекурсией от детей к родителю — так папка, опустевшая после чистки
     * детей, тоже уходит, и одного прохода хватает.
     */
    fun sweepEmptyDirs(context: Context, root: File): Int {
        val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return 0
        var removed = 0
        fun walk(dir: File) {
            val kids = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: return
            for (k in kids) {
                val directory = runCatching {
                    android.system.OsConstants.S_ISDIR(android.system.Os.lstat(k.path).st_mode)
                }.getOrDefault(false)
                if (directory) walk(k)
            }
            val canon = runCatching { dir.canonicalFile }.getOrNull() ?: return
            if (canon.path == rootCanon.path) return   // корень не трогаем
            if (!isEmptyDir(canon)) return
            if (deleteLocalTree(canon)) {
                Diag.log(context, "files", "разовая уборка: убрал пустую папку ${canon.path}")
                removed++
            }
        }
        walk(rootCanon)
        return removed
    }

    /**
     * То же самое, но через СИСТЕМНУЮ папку (SAF), без «Доступа ко всем файлам»
     * (06.12.2026, просьба Сержа: «а если разрешение не дано — почему не
     * спросить и не сделать?»).
     *
     * Обходим дерево тем же детским запросом, что и скан полки: папка пуста —
     * удаляем её документ, потом говорим родителю, что он тоже опустел. Корень
     * ([treeDocId]) не трогаем никогда. Глубина ограничена: у дерева книг она
     * маленькая, а защита от петли пусть будет.
     *
     * Возвращает число убранных папок. Исключения наружу не отдаём — вызывающий
     * пишет причину в журнал: «не смогли» здесь не ошибка, а «нечего убирать»
     * или «проводник не даёт».
     */
    fun sweepEmptyDirsSaf(context: Context, tree: Uri, rootDocId: String): Int {
        var removed = 0
        fun walk(docId: String, depth: Int): Boolean {
            if (depth > 8) return false
            val kids = ArrayList<Pair<String, Boolean>>()
            val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            runCatching {
                context.contentResolver.query(
                    query,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val dir = c.getString(1) == DocumentsContract.Document.MIME_TYPE_DIR
                        kids.add(id to dir)
                    }
                }
            }.getOrElse { return false }   // не прочитать — «не судим», папку оставляем
            var empty = true
            for ((id, isDir) in kids) {
                if (isDir) {
                    if (walk(id, depth + 1)) {
                        val u = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val ok = runCatching {
                            DocumentsContract.deleteDocument(context.contentResolver, u)
                        }.getOrDefault(false)
                        if (ok) removed++ else empty = false
                    } else {
                        empty = false
                    }
                } else {
                    empty = false
                }
            }
            return empty && kids.isNotEmpty()
        }
        runCatching { walk(rootDocId, 0) }
        return removed
    }

    /** Кэш сопоставления выбранной папки (19.12.2026, замер на «очистить вкладку» из
     *  2643 книг): [book] зовёт это на КАЖДУЮ снимаемую запись, а внутри — чтение
     *  настроек, проверка «Доступа ко всем файлам» и `resolveDir`, то есть пара
     *  запросов в system_server на книгу. Кэшируем и отрицательный ответ (папки нет,
     *  доступа нет — это тоже ответ), иначе на телефоне без полного доступа те же
     *  тысячи обращений остаются.
     *
     *  Десять секунд, а не вечно: за это окно человек не успевает выбрать другую
     *  папку и вернуться удалять, а сама смена адреса сбрасывает кэш по несовпадению
     *  строки дерева. Отказ «файл стереть не вышло» от такой страховки не меняется:
     *  он перепроверяется на месте. */
    private const val TREE_CACHE_MS = 10_000L
    private var treeCacheKey: String? = null
    private var treeCacheAt = 0L
    private var treeCache: TreePaths? = null
    private var treeCached = false

    @Synchronized
    fun treeResolver(context: Context): TreePaths? {
        val treeStr = prefs(context).getString(LibraryActivity.KEY_TREE, null)
        val now = android.os.SystemClock.elapsedRealtime()
        if (treeCached && treeCacheKey == treeStr && now - treeCacheAt < TREE_CACHE_MS) {
            return treeCache
        }
        val resolved = runCatching { resolveTree(context, treeStr) }.getOrNull()
        treeCacheKey = treeStr
        treeCacheAt = now
        treeCache = resolved
        treeCached = true
        return resolved
    }

    private fun resolveTree(context: Context, treeStr: String?): TreePaths? {
        if (treeStr == null) return null
        if (!AllFiles.granted(context)) return null
        val tree = runCatching { treeStr.toUri() }.getOrNull() ?: return null
        val dir = AllFiles.resolveDir(context, tree) ?: return null
        // Папка обязана СУЩЕСТВОВАТЬ (19.12.2026, проверка на эмуляторе): человек
        // переставил настройку на несуществующий каталог, `resolveDir` его всё равно
        // вернул, журнал сказал «папка сопоставлена» — и потратил 2,6 с на
        // канонизацию путей по несуществующей папке. Два противоречивых утверждения
        // в одном логе сбивают с толку при разборе чужой жалобы.
        if (!dir.isDirectory) return null
        val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?: return null
        return TreePaths(dir, docId)
    }

    // Кэш ответов [diskPathOf]: адрес книги → путь на диске. Пустая строка значит
    // «это не путь нашей папки» (null в ConcurrentHashMap хранить нельзя).
    private val diskPathCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val DISK_PATH_MAX = 20000

    /** Индекс «путь на диске → адреса записей этого пути» (см. [pathIndex]):
     *  [pathIdxRoot] — папка, для которой он построен, [pathIdxFrom] — список
     *  реестра вне пачки. Живёт до конца пачки удаления. */
    private var pathIdx: HashMap<String, MutableList<String>>? = null
    private var pathIdxFrom: List<BookRecord>? = null
    private var pathIdxRoot: String? = null

    /** Один проход по полке: путь на диске → адреса записей этого пути. Нужен для
     *  поиска близнецов без перебора реестра на каждую снимаемую книгу
     *  (см. [book]).
     *  Внутри пачки индекс живёт до её конца: сверять его по ссылке на список
     *  реестра было бы то же квадратичное перебирание, потому что каждое снятие
     *  книги отдаёт BookStore НОВЫМ списком. Устаревший адрес в списке близнецов
     *  безопасен — BookStore.removeAll его просто не найдёт. Вне пачки индекс
     *  протухает вместе со списком реестра. */
    private fun pathIndex(context: Context, tp: TreePaths): Map<String, List<String>>? {
        val all = BookStore.all(context)
        val root = tp.dir.absolutePath
        val cached = pathIdx
        if (cached != null && pathIdxRoot == root &&
            (deferDepth > 0 || pathIdxFrom === all)
        ) {
            return cached
        }
        val idx = HashMap<String, MutableList<String>>(all.size)
        for (r in all) {
            val p = diskPathOf(r.uri, tp) ?: continue
            idx.getOrPut(p) { ArrayList() }.add(r.uri)
        }
        pathIdx = idx
        pathIdxFrom = all
        pathIdxRoot = root
        return idx
    }

    /** Реальный путь файла на диске по uri записи, если файл лежит в выбранной
     *  папке: file:// — путь как есть; content://-документ дерева — дерево +
     *  относительный путь документа. Чужой uri (не наша папка, сторонний
     *  провайдер) — null, такой файл сравнить с другими нельзя.
     *
     *  Ответ запоминается (18.12.2026, жалоба тестера на долгую загрузку
     *  библиотеки): `canonicalPath` — это настоящий запрос к файловой системе, а
     *  полка спрашивает путь каждой записи при КАЖДОМ своём показе (склейка
     *  дублей одного файла). Две тысячи записей — две тысячи системных вызовов на
     *  ровном месте. Путь от адреса книги не меняется, поэтому кэш держим в
     *  памяти процесса. Ключ — адрес плюс выбранная папка: сменят папку, старые
     *  ответы не подойдут. */
    fun diskPathOf(uriStr: String, tp: TreePaths): String? {
        val cacheKey = tp.dir.absolutePath + "\u0001" + uriStr
        diskPathCache[cacheKey]?.let { return it.ifEmpty { null } }
        val resolved = resolveDiskPath(uriStr, tp) ?: ""
        if (diskPathCache.size >= DISK_PATH_MAX) diskPathCache.clear()
        diskPathCache[cacheKey] = resolved
        return resolved.ifEmpty { null }
    }

    private fun resolveDiskPath(uriStr: String, tp: TreePaths): String? {
        val uri = runCatching { uriStr.toUri() }.getOrNull() ?: return null
        return try {
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).canonicalPath }
                "content" -> {
                    val doc = DocumentsContract.getDocumentId(uri) ?: return null
                    val prefix = tp.treeDocId + "/"
                    if (!doc.startsWith(prefix)) return null
                    var rel = doc.substring(prefix.length)
                    if (rel.contains("%")) rel = Uri.decode(rel)
                    File(tp.dir, rel).canonicalPath
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
