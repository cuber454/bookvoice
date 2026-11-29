package com.cuber.bookvoice

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File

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

    /** Ссылки удаляем как записи каталога. Их содержимое находится за пределами обхода. */
    fun deleteLocalTree(file: File): Boolean {
        val stat = Os.lstat(file.path)
        if (!OsConstants.S_ISDIR(stat.st_mode)) return file.delete()
        val children = file.listFiles() ?: return false
        var deleted = true
        for (child in children) {
            deleted = deleteLocalTree(child) && deleted
        }
        return deleted && file.delete()
    }

    /** Папка книг, сопоставленная с реальным каталогом на диске. */
    class TreePaths(val dir: File, val treeDocId: String, val authority: String)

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
            (insideBooks(path, tp) || insideBookTree(context, uri))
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
        val toRemove = arrayListOf(rec.uri)
        if (path != null) {
            BookStore.all(context).forEach { r ->
                if (r.uri != rec.uri && diskPathOf(r.uri, tp) == path) toRemove.add(r.uri)
            }
        }
        val removed = BookStore.removeAll(context, toRemove)
        if (removed.none { it.uri == rec.uri }) {
            return Outcome(removed = false, fileGone = deleted || fileWasMissing, fileWasMissing = fileWasMissing)
        }
        // Синхронизация (msg6142): «здесь книги нет» само по себе между
        // устройствами не едет — оставляем метку удаления, по ней книга уйдёт с
        // полки второго устройства. Синхронизация выключена — метка не ставится.
        SyncStore.recordDelete(context, rec.name)
        // msg3081+: разобранный кэш книги больше не нужен — книги на полке нет
        // (при withFiles = false файл остаётся, но запись тоже уходит).
        removed.forEach { BookCache.remove(context, it.uri.toUri()) }
        // Прятать от скана можно только то, что осталось НАМЕРЕННО: скан нашёл бы
        // файл заново — и по своему адресу, и по адресу убранного близнеца.
        if (!withFiles) {
            removed.forEach { hideFromScan(context, it.uri) }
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
    private fun insideBookTree(context: Context, uri: Uri?): Boolean {
        if (uri?.scheme != "content") return false
        val treeStr = prefs(context).getString(LibraryActivity.KEY_TREE, null) ?: return false
        return LibraryImport.throughTree(uri, treeStr.toUri()) != null
    }

    /** Спрятать uri от авто-скана папки: запись удалена или склеена, но сам
     *  файл остаётся в папке — без скрытия скан вернул бы его строкой. */
    @Synchronized
    fun hideFromScan(context: Context, uriStr: String) {
        val p = prefs(context)
        val set = (p.getStringSet(KEY_HIDDEN, null) ?: emptySet()).toMutableSet()
        if (set.add(uriStr)) {
            p.edit { putStringSet(KEY_HIDDEN, set) }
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
        val p = prefs(context)
        val set = (p.getStringSet(KEY_HIDDEN_PATHS, null) ?: emptySet()).toMutableSet()
        if (set.add(path)) {
            p.edit { putStringSet(KEY_HIDDEN_PATHS, set) }
        }
    }

    fun treeResolver(context: Context): TreePaths? {
        val treeStr = prefs(context).getString(LibraryActivity.KEY_TREE, null) ?: return null
        if (!AllFiles.granted(context)) return null
        val tree = runCatching { treeStr.toUri() }.getOrNull() ?: return null
        val dir = AllFiles.resolveDir(tree) ?: return null
        val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?: return null
        return TreePaths(dir, docId, tree.authority ?: return null)
    }

    /** Реальный путь файла на диске по uri записи, если файл лежит в выбранной
     *  папке: file:// — путь как есть; content://-документ дерева — дерево +
     *  относительный путь документа. Чужой uri (не наша папка, сторонний
     *  провайдер) — null, такой файл сравнить с другими нельзя. */
    fun diskPathOf(uriStr: String, tp: TreePaths): String? {
        val uri = runCatching { uriStr.toUri() }.getOrNull() ?: return null
        return try {
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).canonicalPath }
                "content" -> {
                    if (uri.authority != tp.authority) return null
                    val doc = DocumentsContract.getDocumentId(uri) ?: return null
                    val prefix = if (tp.treeDocId.endsWith(':')) tp.treeDocId else tp.treeDocId + "/"
                    if (!doc.startsWith(prefix)) return null
                    val canonicalRoot = tp.dir.canonicalPath
                    val file = File(tp.dir, doc.substring(prefix.length)).canonicalPath
                    file.takeIf { it.startsWith(canonicalRoot + File.separator) }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
