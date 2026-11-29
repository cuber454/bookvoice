package com.cuber.bookvoice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.core.net.toUri
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import kotlin.math.abs

/**
 * Обложки для карточек-сетки на полке (23.09.2026, просьба Сергея: «хочу, чтобы
 * показывалось как в FBReader»).
 *
 * Правила, ради которых это написано именно так:
 *
 * 1. **Обложка — украшение, а не элемент.** Для диктора карточка остаётся одним
 *    узлом с названием, автором и процентом (см. BookAdapter.cardText); картинка
 *    помечена как неважная для доступности. Иначе на каждой книге диктор
 *    говорил бы «картинка», и свайпов стало бы вдвое больше.
 * 2. **Чего нет — дорисовываем.** Настоящую обложку можно достать не у всякой
 *    книги: в TXT, DOCX и ODT её нет вовсе. Вместо серой дыры рисуем обложку из
 *    названия (как делает FBReader на скриншоте Сергея): цветной фон,
 *    название словами. Вёрстка от этого не прыгает — размер всегда один.
 * 3. **Файл книги — не наш, читаем бережно.** Книга лежит в чужом дереве
 *    (SAF), открывается потоком. Поэтому FB2 разбираем потоково (XmlPullParser),
 *    а EPUB — несколькими проходами по архиву, каждый до первой нужной записи.
 *    Целиком в память книгу не тянем: она бывает в десятки мегабайт.
 * 4. **Считаем один раз.** Готовые байты картинки кладём на диск
 *    (`filesDir/covers`), декодированный битмап — в память. Каталог подрезаем
 *    по объёму и по числу файлов, чтобы он не рос бесконечно; в настройках
 *    обложки входят в ОБЩУЮ строку «Кэш» — отдельной настройки у них нет по
 *    просьбе Сергея (23.09.2026), поэтому и размер, и очистка общие с
 *    разобранным текстом ([BookCache]).
 *
 * Обложек нет в кэше книги — она достаётся в фоне одной ниткой: полка из
 * трёхсот книг не должна думать вместо того, чтобы открываться.
 */

/** Откуда карточка-сетка берёт картинку. Реализация — [BookCovers]. */
interface CoverSource {
    /** Готовая обложка из памяти; null — ещё не достали (или её нет). */
    fun cached(rec: BookRecord): Bitmap?

    /** Что показать, пока настоящая обложка не готова: нарисованная из названия. */
    fun placeholder(rec: BookRecord): Bitmap?

    /** Достать настоящую обложку в фоне. [onReady] — в главном потоке. */
    fun request(rec: BookRecord, onReady: (Bitmap) -> Unit)
}

internal class BookCovers(
    private val appContext: Context,
    /** Размер, под который декодируем и рисуем: карточка сетки. */
    private val widthPx: Int,
    private val heightPx: Int,
) : CoverSource {

    internal companion object {
        /** Потолок на картинку обложки: больше в книгах не бывает, а память конечна. */
        const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

        /** Потолок на служебный XML (контейнер EPUB, опись, страница обложки). */
        const val MAX_XML_BYTES = 1024 * 1024

        /** Потолок на книгу внутри архива: fb2 в zip бывает большим. */
        const val MAX_ZIP_BOOK_BYTES = 32 * 1024 * 1024

        /** С какого времени рисование заглушки считаем заметным и пишем в журнал.
         *  Кадр при 60 Гц — 16 мс; берём половину, чтобы видеть приближение. */
        const val SLOW_DRAW_MS = 8L

        /** С какого времени чтение обложки из кэша считаем медленным (обычно
         *  единицы миллисекунд; всё, что дольше, — повод посмотреть в журнал). */
        const val SLOW_LOAD_MS = 50L

        /** Верхняя граница плотности отрисовки очень маленьких PDF-страниц. */
        const val MAX_PDF_DPI = 200f

        /** Качество JPEG для отрисованной страницы: обложка в карточке, потерь
         *  не видно, а весит в разы меньше PNG. */
        const val JPEG_QUALITY = 85

        /** Пустой лист: сколько точек должно совпасть с фоном. Порог строгий
         *  нарочно — титульный лист текстового PDF (пара строк на белом) обязан
         *  показываться, а не подменяться заглушкой. 99,85% значит, что «чернил»
         *  на странице меньше 0,15% — это уже действительно пустой лист. */
        const val BLANK_UNIFORM = 0.9985f

        /** Пустым считаем только СВЕТЛЫЙ ровный лист: однотонная тёмная обложка —
         *  это обложка, а не пустая страница. */
        const val BLANK_LIGHT = 0.85f

        /** Сетка выборки для оценки пустоты: 64×64 точек на страницу. */
        const val BLANK_GRID = 64

        /** Насколько цвет точки может отличаться от фона и всё ещё считаться
         *  фоном (по каждой составляющей). */
        const val BLANK_TOLERANCE = 16

        /** Сколько файлов обложек держим на диске. */
        const val MAX_CACHE_FILES = 300

        /** Потолок кэша обложек по объёму (23.09.2026): в строке настроек
         *  «Кэш» показан ОБЩИЙ объём вместе с разобранным текстом, и своей
         *  отдельной строки у обложек нет — Сергей просил оставить одну
         *  настройку, как было. Поэтому обложки подрезаются по байтам, а не
         *  по числу файлов: одна обложка весит 50 КБ, другая полмегабайта. */
        const val MAX_CACHE_BYTES = 32L * 1024L * 1024L

        /** Цвета для нарисованных обложек: приглушённые, чтобы не рябило. */
        val PALETTE = intArrayOf(
            0xFF6D4C41.toInt(), // коричневый
            0xFF455A64.toInt(), // синий серый
            0xFF5D4037.toInt(), // тёмно-коричневый
            0xFF37474F.toInt(), // графит
            0xFF4E342E.toInt(), // кофе
            0xFF33691E.toInt(), // тёмно-зелёный
            0xFF4A148C.toInt(), // фиолетовый
            0xFF880E4F.toInt(), // винный
            0xFF01579B.toInt(), // синий
            0xFF3E2723.toInt(), // почти чёрный
        )

        /** Общее на всё приложение: окно библиотеки открывается заново, а
         *  кэш обложек переезжать вместе с ним не должен. */
        private val main = Handler(Looper.getMainLooper())

        /** Одна нитка: распаковка архива — работа тяжёлая, а обложек нужно немного. */
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "book-covers").apply { isDaemon = true }
        }

        private val memory = object : LruCache<String, Bitmap>(memoryBudget()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }

        /** Восьмая часть доступной приложению памяти под обложки: на полке их видно
         *  единицы, но при быстрой прокрутке кэш растёт. */
        private fun memoryBudget(): Int {
            val max = Runtime.getRuntime().maxMemory() / 1024
            return (max / 8).toInt().coerceAtLeast(4 * 1024)
        }

        private var coverDir: File? = null

        /** Книги, у которых обложки нет: второй раз файл не открываем. */
        private val missing = java.util.Collections.synchronizedSet(HashSet<String>())

        /** Книги, обложка которых уже достаётся: повторно в очередь не ставим. */
        private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())

        /** Каталог кэша обложек одним местом: и у окна полки, и у общей
         *  очистки кэша в настройках он должен быть один и тот же. */
        private fun dirOf(context: Context): File =
            coverDir ?: File(context.filesDir, "covers").also { coverDir = it }

        /** Файл обложки книги: имя из хэша адреса, внутри — байты картинки. */
        private fun diskFileOf(context: Context, key: String): File =
            File(dirOf(context), "${diskNameOf(key)}.img")

        /** Рядом — размер файла книги на момент доставания обложки. По нему
         *  видно, что книгу заменили по тому же адресу (тот же приём, что в
         *  BookCache.signature): кэш обложки тогда снимается и берётся заново. */
        private fun sizeFileOf(context: Context, key: String): File =
            File(dirOf(context), "${diskNameOf(key)}.size")

        private fun diskNameOf(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }.take(32)
        }

        /** Подрезать кэш обложек: сначала по объёму ([MAX_CACHE_BYTES]), вторым
         *  предохранителем — по числу файлов ([MAX_CACHE_FILES]). Сносим самые
         *  давно не использованные (дату обращения обновляем при чтении).
         *  Считаем по факту, как BookCache.usedBytes: тогда в цифру попадают и
         *  файлы-сироты прошлых версий. */
        private fun prune(d: File) {
            val files = d.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".img") }
                ?.sortedBy { it.lastModified() } ?: return
            var total = files.sumOf { it.length() }
            var index = 0
            while (index < files.size &&
                (total > MAX_CACHE_BYTES || files.size - index > MAX_CACHE_FILES)
            ) {
                val f = files[index++]
                val len = f.length()
                if (f.delete()) {
                    total -= len
                    // Рядом лежал размер оригинала — уходит вместе с картинкой.
                    runCatching {
                        File(f.parentFile, f.name.removeSuffix(".img") + ".size").delete()
                    }
                }
            }
        }

        /** Сколько места заняли обложки: цифра складывается с разобранным текстом
         *  в ОДНОЙ строке «Кэш» в настройках — отдельной настройки у обложек
         *  нет по просьбе Сергея (23.09.2026). */
        fun usedBytes(context: Context): Long {
            var total = 0L
            dirOf(context).listFiles()?.forEach { if (it.isFile) total += it.length() }
            return total
        }

        /** Очистка кэша обложек — та же кнопка, что чистит разобранный текст. */
        fun clearAll(context: Context) {
            var n = 0
            dirOf(context).listFiles()?.forEach { if (it.isFile && it.delete()) n++ }
            memory.evictAll()
            missing.clear()
            inFlight.clear()
            Diag.log(context, "cache", "обложки очищены вручную: файлов $n")
        }

        /** Книга ушла из библиотеки (удаление, очистка категории, склейка
         *  дублей) — убираем и её обложку, как убираем разобранный текст.
         *  Иначе картинки удалённых книг лежат в кэше сиротами. */
        fun remove(context: Context, uri: Uri) {
            val key = uri.toString()
            runCatching { diskFileOf(context, key).delete() }
            runCatching { sizeFileOf(context, key).delete() }
            memory.remove(key)
            missing.remove(key)
        }
    }

    override fun cached(rec: BookRecord): Bitmap? = memory.get(cacheKey(rec))

    override fun placeholder(rec: BookRecord): Bitmap? {
        val title = rec.displayTitle.trim().ifEmpty { return null }
        val key = "ph|$widthPx x $heightPx|$title"
        memory.get(key)?.let { return it }
        // Заглушка рисуется в ГЛАВНОМ потоке — единственная работа по обложкам,
        // которая вообще может подёргать прокрутку. Поэтому её время пишем в
        // журнал (начиная с заметного порога): после проверки на телефоне
        // видно, стоит ли это оптимизировать, а не гадать.
        val started = System.nanoTime()
        val drawn = runCatching { drawPlaceholder(title) }.getOrNull() ?: return null
        val ms = (System.nanoTime() - started) / 1_000_000
        if (ms >= SLOW_DRAW_MS) {
            Diag.log(appContext, "covers", "заглушка «$title»: $ms мс (рисуется в главном потоке)")
        }
        memory.put(key, drawn)
        return drawn
    }

    override fun request(rec: BookRecord, onReady: (Bitmap) -> Unit) {
        val key = cacheKey(rec)
        memory.get(key)?.let { onReady(it); return }
        if (missing.contains(key)) return
        if (!inFlight.add(key)) return
        worker.execute {
            val started = System.nanoTime()
            val ms = { (System.nanoTime() - started) / 1_000_000 }
            try {
                // Размер оригинала спрашиваем один раз на попытку: по нему
                // понимаем, не заменили ли книгу под тем же адресом.
                val sourceBytes = runCatching { rec.uri.toUri() }.getOrNull()
                    ?.let { sourceSize(it) } ?: -1L
                val fromDisk = loadFromDisk(key, sourceBytes)
                if (fromDisk != null && ms() >= SLOW_LOAD_MS) {
                    // Обложка нашлась в кэше, но диск ответил медленно — это
                    // видно в журнале (медленная карта памяти, занятый файл).
                    Diag.log(appContext, "covers", "обложка ${rec.name}: из кэша, ${ms()} мс")
                }
                val bmp = if (fromDisk != null) {
                    fromDisk
                } else {
                    val bytes = extract(rec)
                    if (bytes == null) {
                        // Так выглядит и «в книге обложки нет» (TXT, DOCX, ODT),
                        // и битый файл. В журнале это одна строка на книгу — по
                        // ней видно, у каких книг картинка не досталась.
                        Diag.log(appContext, "covers", "обложки нет: ${rec.name} (${ms()} мс)")
                        missing.add(key)
                        null
                    } else {
                        saveToDisk(key, bytes, sourceBytes)
                        val decoded = decode(bytes)
                        Diag.log(
                            appContext, "covers",
                            "обложка ${rec.name}: ${bytes.size} байт, ${ms()} мс, " +
                                if (decoded == null) "картинка не разобралась" else "показана",
                        )
                        decoded
                    }
                }
                if (bmp == null) {
                    // Второй раз за этой книгой не ходим: распаковка стоит времени.
                    missing.add(key)
                    return@execute
                }
                memory.put(key, bmp)
                main.post { onReady(bmp) }
            } finally {
                inFlight.remove(key)
            }
        }
    }

    /** Ключ кэша — адрес книги: он же признак «та же книга» для адаптера. */
    private fun cacheKey(rec: BookRecord): String = rec.uri

    // ---------------- Диск ----------------

    /** Каталог кэша обложек. Лежит в filesDir приложения: обложки — наши
     *  производные данные, в папке книг им делать нечего. */
    private fun dir(): File = dirOf(appContext)

    private fun diskFile(key: String): File = diskFileOf(appContext, key)

    private fun sizeFile(key: String): File = sizeFileOf(appContext, key)

    /** Размер файла книги: по нему понимаем, что книгу заменили. Для обычного
     *  пути берём с диска, для системного адреса (SAF) — запросом, как это
     *  делает BookCache.signature. Недоступно — -1, тогда просто не проверяем. */
    private fun sourceSize(uri: Uri): Long {
        if (uri.scheme == "file") {
            val path = uri.path ?: return -1L
            val f = File(path)
            return if (f.isFile) f.length() else -1L
        }
        return runCatching {
            appContext.contentResolver
                .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
                } ?: -1L
        }.getOrElse { -1L }
    }

    private fun loadFromDisk(key: String, sourceBytes: Long): Bitmap? = runCatching {
        val f = diskFile(key)
        if (!f.isFile) return null
        val recorded = sizeFile(key).takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim().toLongOrNull() }.getOrNull() }
        if (recorded != null && sourceBytes >= 0 && recorded != sourceBytes) {
            Diag.log(
                appContext, "covers",
                "обложка ${f.name}: файл книги изменился ($recorded → $sourceBytes), достаю заново",
            )
            f.delete()
            sizeFile(key).delete()
            return null
        }
        // Обращение к кэшу — свежая дата использования: подрезка сносит самые
        // давно ненужные, а не самые старые по появлению.
        f.setLastModified(System.currentTimeMillis())
        decode(f.readBytes())
    }.getOrNull()

    private fun saveToDisk(key: String, bytes: ByteArray, sourceBytes: Long) {
        runCatching {
            val d = dir()
            d.mkdirs()
            diskFile(key).writeBytes(bytes)
            if (sourceBytes >= 0) sizeFile(key).writeText(sourceBytes.toString())
            prune(d)
        }
    }

    // ---------------- Достать обложку из книги ----------------

    private fun extract(rec: BookRecord): ByteArray? {
        val name = rec.name.lowercase(Locale.ROOT)
        val uri = runCatching { rec.uri.toUri() }.getOrNull() ?: return null
        return runCatching {
            // Архив определяем по СОДЕРЖИМОМУ, а не по имени: книги приходят
            // архивом под именем .fb2 — Сергей прислал именно такую («Карточные
            // игры России»), и разбор книги делает так же (BookParser.isZip).
            // По имени мы бы прочли архив как XML и обложки не нашли.
            if (looksLikeZip(uri)) {
                zipCover(uri)
            } else {
                when {
                    name.endsWith(".fb2") || name.endsWith(".xml") -> open(uri)?.use { fb2Cover(it) }
                    name.endsWith(".epub") -> epubCover { open(uri) }
                    // PDF: картинки-обложки в файле нет, её надо отрисовать из
                    // первой страницы (так делает и FBReader — Сергей сверил на
                    // одних и тех же книгах, 23.09.2026).
                    name.endsWith(".pdf") -> pdfCover(uri)
                    else -> null
                }
            }
        }.onFailure {
            // Сбой разбора не должен ронять полку, но обязан быть виден в журнале:
            // иначе «у книги нет обложки» и «мы не смогли её достать» не различить.
            Diag.log(appContext, "covers", "обложка ${rec.name}: сбой разбора (${it.message})")
        }.getOrNull()
    }

    /** Архив ли это — по первым четырём байтам, как BookParser.isZip. Из потока
     *  читаем ровно эти байты и закрываем: SAF-поток не перематывается, а тянуть
     *  книгу целиком ради проверки нельзя. */
    private fun looksLikeZip(uri: Uri): Boolean {
        val head = open(uri)?.use { input ->
            val buf = ByteArray(4)
            var read = 0
            while (read < 4) {
                val n = input.read(buf, read, 4 - read)
                if (n <= 0) break
                read += n
            }
            if (read == 4) buf else null
        } ?: return false
        return BookParser.isZip(head)
    }

    /** Обложка книги из архива. Открываем архив столько раз, сколько нужно
     *  проходов: поток из SAF не перематывается, зато каждый проход дешёвый —
     *  до первой подходящей записи. Вложенные архивы (zip в zip) не разбираем:
     *  там окажется нарисованная заглушка с названием. */
    private fun zipCover(uri: Uri): ByteArray? {
        val again = { open(uri) }
        // FB2 — обычный случай такого архива.
        val fb2 = zipEntry(again, { it.endsWith(".fb2") }, MAX_ZIP_BOOK_BYTES)
            // .xml берём, но не служебный из чужого архива: у epub внутри zip
            // первым .xml идёт META-INF/container.xml, и он бы всё испортил.
            ?: zipEntry(
                again,
                { it.endsWith(".xml") && !it.startsWith("meta-inf/") },
                MAX_ZIP_BOOK_BYTES,
            )
        if (fb2 != null) return fb2Cover(ByteArrayInputStream(fb2))
        val epub = zipEntry(again, { it.endsWith(".epub") }, MAX_ZIP_BOOK_BYTES) ?: return null
        return epubCover { ByteArrayInputStream(epub) }
    }

    private fun open(uri: Uri): InputStream? =
        runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()

    // ---------------- PDF ----------------

    /** Обложка PDF: в файле картинки-обложки нет, «обложка» — первая страница,
     *  её надо отрисовать. Рисуем системным отрисовщиком Android
     *  ([android.graphics.pdf.PdfRenderer], внутри PDFium): он нативный, быстрый
     *  и понимает то, чего нет у pdfbox-android, — в первую очередь JPEG 2000.
     *  На этом и споткнулась первая версия: у «Человека и мира» (5 класс) обложка
     *  в JPEG 2000, pdfbox отдавал вместо неё пустой лист, и книга получала
     *  нарисованную заглушку — Сергей прислал файл, и это видно по нему
     *  (23.09.2026). pdfbox остаётся ЗАПАСНЫМ путём: он открывает файл потоком и
     *  снимает пустой пароль там, где системный отрисовщик откажет.
     *
     *  Картинку берём с пропорциями страницы и ограничиваем обе стороны,
     *  чтобы у длинной страницы обложка тоже помещалась в память.
     *
     *  Пустой (ровный светлый) лист обложкой не считается — см. [looksBlank].
     *  Отдаём JPEG-байты: дальше путь тот же, что у FB2 и EPUB — кэш на диск,
     *  проверка размера оригинала, декодирование под карточку. */
    private fun pdfCover(uri: Uri): ByteArray? {
        val bmp = renderFirstPage(uri) ?: return null
        return try {
            val ink = pageInk(bmp)
            val blank = ink.backgroundShare >= BLANK_UNIFORM && ink.brightness >= BLANK_LIGHT
            Diag.log(
                appContext, "covers",
                "обложка PDF: первая страница, фон ${(ink.backgroundShare * 1000).toInt() / 10f}% " +
                    "(яркость ${(ink.brightness * 100).toInt()}%, чернил " +
                    "${((1f - ink.backgroundShare) * 1000).toInt() / 10f}%) — " +
                    if (blank) "пустой лист, рисую заглушку" else "показываю",
            )
            if (blank) null else encodeJpeg(bmp)
        } finally {
            bmp.recycle()
        }
    }

    private fun renderFirstPage(uri: Uri): Bitmap? =
        renderWithPdfRenderer(uri) ?: renderWithPdfbox(uri)

    /** Первая страница системным отрисовщиком. Ошибки не пробрасываем: не вышло —
     *  пробуем pdfbox-ом, а не выйдет и там — карточка получит заглушку. */
    private fun renderWithPdfRenderer(uri: Uri): Bitmap? {
        val fd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }
            .getOrNull() ?: return null
        return fd.use { descriptor ->
            runCatching {
                PdfRenderer(descriptor).use { renderer ->
                    if (renderer.pageCount <= 0) return@use null
                    renderer.openPage(0).use { page ->
                        val ptWidth = page.width
                        val ptHeight = page.height
                        if (ptWidth <= 0 || ptHeight <= 0) return@use null
                        val scale = pdfCoverScale(ptWidth.toFloat(), ptHeight.toFloat())
                        val w = (ptWidth * scale).toInt().coerceAtLeast(1)
                        val h = (ptHeight * scale).toInt().coerceAtLeast(1)
                        val bmp = createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        // Белая подложка: страница бывает с прозрачностью, и тогда
                        // пустой лист выглядел бы чёрным прямоугольником.
                        try {
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        } catch (e: Exception) {
                            bmp.recycle()
                            throw e
                        }
                        bmp
                    }
                }
            }.onFailure {
                Diag.log(appContext, "covers", "обложка PDF: системный отрисовщик не смог (${it.message})")
            }.getOrNull()
        }
    }

    /** Запасной путь: pdfbox. Он уже в проекте для текста PDF, умеет открывать
     *  файл потоком и снимать пустой пароль — но, в отличие от системного
     *  отрисовщика, НЕ умеет JPEG 2000 (в pdfbox-android нет такого декодера),
     *  поэтому на таких страницах получается пустой лист. */
    private fun renderWithPdfbox(uri: Uri): Bitmap? {
        var doc: PDDocument? = null
        return try {
            val scratch = File(appContext.cacheDir, "pdf_covers").apply { mkdirs() }
            val mem = MemoryUsageSetting.setupTempFileOnly().setTempDir(scratch)
            doc = open(uri)?.use { PDDocument.load(it, mem) } ?: return null
            if (doc.numberOfPages <= 0) return null
            // Зашифрованные с пустым паролем открываем — как в PdfParser.
            if (doc.isEncrypted) runCatching { doc.setAllSecurityToBeRemoved(true) }
            val page = doc.getPage(0)
            val box = page.cropBox ?: return null
            val sideways = page.rotation % 180 != 0
            val ptWidth = if (sideways) box.height else box.width
            val ptHeight = if (sideways) box.width else box.height
            if (ptWidth <= 0f || ptHeight <= 0f || !ptWidth.isFinite() || !ptHeight.isFinite()) return null
            val dpi = (72f * pdfCoverScale(ptWidth, ptHeight)).coerceAtMost(MAX_PDF_DPI)
            PDFRenderer(doc).renderImageWithDPI(0, dpi, ImageType.RGB)
        } catch (_: OutOfMemoryError) {
            // Большой PDF на слабом телефоне: не роняем полку, показываем заглушку.
            Diag.log(appContext, "covers", "обложка PDF: не влезла в память")
            null
        } catch (t: Throwable) {
            Diag.log(appContext, "covers", "обложка PDF: pdfbox не отрисовал (${t.message})")
            null
        } finally {
            runCatching { doc?.close() }
        }
    }

    private fun pdfCoverScale(width: Float, height: Float): Float =
        minOf(widthPx / width, 2f * heightPx / height)

    private fun encodeJpeg(bmp: Bitmap): ByteArray? {
        val out = ByteArrayOutputStream()
        val ok = bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return if (ok) out.toByteArray() else null
    }

    /** Что на отрисованной странице: доля точек фона (самого частого цвета) и
     *  яркость этого фона. Берём разреженную сетку — нам нужен не портрет
     *  страницы, а ответ «лист совсем пустой или нет», а полный проход по
     *  картинке стоил бы сотни миллисекунд на каждой книге. */
    private class PageInk(val backgroundShare: Float, val brightness: Float)

    private fun pageInk(bmp: Bitmap): PageInk {
        val stepX = (bmp.width / BLANK_GRID).coerceAtLeast(1)
        val stepY = (bmp.height / BLANK_GRID).coerceAtLeast(1)
        val samples = ArrayList<Int>(BLANK_GRID * BLANK_GRID)
        val counts = HashMap<Int, Int>()
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = runCatching { bmp[x, y] }.getOrDefault(0)
                samples.add(p)
                // Грубая корзина цвета: фон ищем «на глаз», дрожание оттенков не мешает.
                val key = p and 0xF0F0F0
                counts[key] = (counts[key] ?: 0) + 1
                x += stepX
            }
            y += stepY
        }
        if (samples.isEmpty()) return PageInk(0f, 0f)
        val bg = counts.maxByOrNull { it.value }?.key ?: return PageInk(0f, 0f)
        var same = 0
        for (p in samples) {
            if (abs(((p shr 16) and 0xFF) - ((bg shr 16) and 0xFF)) <= BLANK_TOLERANCE &&
                abs(((p shr 8) and 0xFF) - ((bg shr 8) and 0xFF)) <= BLANK_TOLERANCE &&
                abs((p and 0xFF) - (bg and 0xFF)) <= BLANK_TOLERANCE
            ) {
                same++
            }
        }
        val r = (bg shr 16) and 0xFF
        val g = (bg shr 8) and 0xFF
        val b = bg and 0xFF
        val brightness = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        return PageInk(same.toFloat() / samples.size, brightness)
    }

    /** Прочитать запись архива по имени (без учёта регистра). Каждый вызов —
     *  свой проход: поток из SAF не перематывается, поэтому архив открывается
     *  заново ([again] даёт свежий поток). */
    private fun zipEntry(again: () -> InputStream?, want: (String) -> Boolean, cap: Int): ByteArray? {
        again()?.use { raw ->
            ZipInputStream(raw).use { zis ->
                while (true) {
                    val entry = try {
                        zis.nextEntry
                    } catch (_: Exception) {
                        null // обрыв архива — что успели, то наше (как в BookParser)
                    } ?: return null
                    if (entry.isDirectory) continue
                    val entryName = entry.name.lowercase(Locale.ROOT)
                    if (want(entryName)) return readCapped(zis, cap)
                }
            }
        }
        return null
    }

    private fun readCapped(input: InputStream, cap: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (total < cap) {
            val n = try {
                input.read(buf, 0, minOf(buf.size, cap - total))
            } catch (_: Exception) {
                -1
            }
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    // ---------------- FB2 ----------------

    /** Обложка FB2: в `<coverpage>` лежит ссылка на картинку, сама картинка —
     *  в `<binary>` (base64) обычно в конце файла. Идём по потоку один раз,
     *  держим в памяти не больше двух картинок: первую встреченную (запасной
     *  вариант) и ту, на которую сослалась обложка. */
    private fun fb2Cover(input: InputStream): ByteArray? {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)

        var coverId: String? = null
        var inCoverPage = false
        var binaryWanted = false
        var binaryId: String? = null
        val text = StringBuilder()
        var matched: ByteArray? = null
        var first: ByteArray? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name.substringAfterLast(':').lowercase(Locale.ROOT)) {
                        "coverpage" -> inCoverPage = true
                        "image" -> if (inCoverPage && coverId == null) {
                            coverId = attributeByLocalName(parser, "href")
                                ?.substringAfterLast('#')?.trim()?.takeIf { it.isNotEmpty() }
                        }
                        "binary" -> {
                            binaryId = attributeByLocalName(parser, "id")?.trim()
                            // Забираем только нужную картинку и, если ссылки нет,
                            // самую первую — она в fb2 и есть обложка.
                            binaryWanted = matched == null && (binaryId == coverId || (coverId == null && first == null))
                            if (binaryWanted) text.setLength(0)
                        }
                    }
                }
                XmlPullParser.TEXT -> if (binaryWanted && text.length < MAX_IMAGE_BYTES * 2) {
                    text.append(parser.text)
                }
                XmlPullParser.END_TAG -> when (parser.name.substringAfterLast(':').lowercase(Locale.ROOT)) {
                    "coverpage" -> inCoverPage = false
                    "binary" -> if (binaryWanted) {
                        binaryWanted = false
                        val bytes = decodeBase64(text.toString())
                        if (bytes != null) {
                            if (binaryId != null && binaryId == coverId) matched = bytes
                            else if (first == null) first = bytes
                        }
                        text.setLength(0)
                    }
                }
            }
            event = try {
                parser.next()
            } catch (_: Exception) {
                XmlPullParser.END_DOCUMENT
            }
        }
        return matched ?: first
    }

    private fun attributeByLocalName(parser: XmlPullParser, local: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).substringAfterLast(':').equals(local, ignoreCase = true)) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun decodeBase64(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return null
        val bytes = runCatching { Base64.decode(clean, Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        return bytes
    }

    // ---------------- EPUB ----------------

    /** Обложка EPUB: сначала `META-INF/container.xml` говорит, где опись (OPF),
     *  в описи картинка обложки помечена свойством `cover-image` (новые книги)
     *  или ссылкой `<meta name="cover">` (старые), а иногда обложка — не
     *  картинка, а отдельная страница XHTML со ссылкой на картинку. Проходим
     *  архив столько раз, сколько нужно, каждый раз до нужной записи. */
    private fun epubCover(again: () -> InputStream?): ByteArray? {
        val container = zipEntry(again, { it == "meta-inf/container.xml" }, MAX_XML_BYTES) ?: return null
        val opfPath = Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(String(container, Charsets.UTF_8))?.groupValues?.get(1)?.let { decodeHref(it) }
            ?: return null
        val opf = zipEntry(again, { it == opfPath.lowercase(Locale.ROOT) }, MAX_XML_BYTES) ?: return null
        val opfText = String(opf, Charsets.UTF_8)
        val opfDir = opfPath.substringBeforeLast('/', "")

        val items = parseManifest(opfText)
        if (items.isEmpty()) return null

        // 1. явная пометка обложки в свойствах предмета (EPUB 3);
        // 2. старая ссылка <meta name="cover" content="..."> (EPUB 2);
        // 3. предмет, чей id или имя файла сами говорят «cover».
        val byProperty = items.firstOrNull { it.properties.contains("cover-image", ignoreCase = true) }
        val coverMetaId = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)
            .findAll(opfText)
            .map { it.value }
            .firstOrNull { attr(it, "name").equals("cover", ignoreCase = true) }
            ?.let { attr(it, "content") }
        val byMeta = items.firstOrNull { it.id.equals(coverMetaId, ignoreCase = true) }
        val byName = items.firstOrNull {
            it.mediaType.startsWith("image/") &&
                (it.id.contains("cover", ignoreCase = true) || it.href.contains("cover", ignoreCase = true))
        }
        val cover = byProperty ?: byMeta ?: byName ?: return null

        val href = cover.href
        val hrefDir = href.substringBeforeLast('/', "")
        var imagePath = joinPath(opfDir, href)

        if (!cover.mediaType.startsWith("image/")) {
            // Обложка-страница: ищем в ней <img src="...">.
            val page = zipEntry(again, { it == imagePath.lowercase(Locale.ROOT) }, MAX_XML_BYTES) ?: return null
            val src = Regex("<img\\b[^>]*\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                .find(String(page, Charsets.UTF_8))?.groupValues?.get(1)?.let { decodeHref(it) }
                ?: return null
            imagePath = joinPath(joinPath(opfDir, hrefDir), src)
        }

        return zipEntry(again, { it == imagePath.lowercase(Locale.ROOT) }, MAX_IMAGE_BYTES)
    }

    private class ManifestItem(val id: String, val href: String, val mediaType: String, val properties: String)

    private fun parseManifest(opf: String): List<ManifestItem> =
        Regex("<item\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(opf).mapNotNull { m ->
            val tag = m.value
            val href = attr(tag, "href") ?: return@mapNotNull null
            ManifestItem(
                id = attr(tag, "id").orEmpty(),
                href = decodeHref(href),
                mediaType = attr(tag, "media-type").orEmpty(),
                properties = attr(tag, "properties").orEmpty(),
            )
        }.toList()

    private fun attr(tag: String, name: String): String? =
        Regex("\\b$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)

    /** Ссылка внутри книги: снимаем якорь и раскодируем проценты (в epub
     *  пробелы в именах файлов пишут как %20). */
    private fun decodeHref(href: String): String =
        Uri.decode(href.substringBefore('#').trim())

    /** Путь записи архива из каталога и относительной ссылки. */
    private fun joinPath(dir: String, href: String): String {
        val parts = ArrayList<String>()
        if (dir.isNotEmpty()) parts.addAll(dir.split('/'))
        for (piece in href.split('/')) {
            when (piece) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(piece)
            }
        }
        return parts.joinToString("/")
    }

    // ---------------- Кодирование и рисование ----------------

    /** Декодировать картинку под размер карточки: полноразмерные обложки
     *  (бывает 2000 точек по длинной стороне) в карточку не нужны. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / 2 / sample >= widthPx || bounds.outHeight / 2 / sample >= heightPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    /** Нарисованная обложка: цветной фон и название словами. Так книга без
     *  картинки выглядит книгой, а не дырой в полке. */
    private fun drawPlaceholder(title: String): Bitmap {
        val bmp = createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = PALETTE[Math.floorMod(title.hashCode(), PALETTE.size)]
        canvas.drawColor(bg)

        val dark = luminance(bg) > 0.6f
        val ink = if (dark) Color.BLACK else Color.WHITE

        // Корешок книги: узкая полоса слева.
        val spine = Paint().apply { color = ink; alpha = 60 }
        canvas.drawRect(0f, 0f, widthPx * 0.035f, heightPx.toFloat(), spine)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = (widthPx * 0.13f).coerceAtLeast(18f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val maxWidth = widthPx * 0.78f
        val lines = wrap(title, paint, maxWidth, maxLines = 6)
        val lineHeight = paint.fontSpacing
        var y = (heightPx - lineHeight * lines.size) / 2f - paint.fontMetrics.top
        for (line in lines) {
            val x = (widthPx - paint.measureText(line)) / 2f
            canvas.drawText(line, x, y, paint)
            y += lineHeight
        }
        return bmp
    }

    /** Разбить название по словам под ширину; длинное слово режем по буквам. */
    private fun wrap(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        val lines = ArrayList<String>()
        val current = StringBuilder()
        for (word in text.split(Regex("\\s+"))) {
            if (word.isEmpty()) continue
            val candidate = if (current.isEmpty()) word else "${current} $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current.setLength(0)
                current.append(candidate)
                continue
            }
            if (current.isNotEmpty()) {
                lines.add(current.toString())
                current.setLength(0)
                if (lines.size == maxLines) break
            }
            var rest = word
            while (paint.measureText(rest) > maxWidth && rest.length > 1) {
                var cut = rest.length - 1
                while (cut > 1 && paint.measureText(rest.substring(0, cut)) > maxWidth) cut--
                lines.add(rest.substring(0, cut))
                rest = rest.substring(cut)
                if (lines.size == maxLines) break
            }
            if (lines.size == maxLines) break
            current.append(rest)
        }
        if (lines.size < maxLines && current.isNotEmpty()) lines.add(current.toString())
        return if (lines.isEmpty()) listOf(text) else lines
    }

    private fun luminance(color: Int): Float {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
