package com.cuber.bookvoice

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cuber.bookvoice.databinding.ActivityLibraryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import kotlin.math.abs
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isVisible

/**
 * Библиотека — стартовый экран приложения.
 *
 * Книги попадают сюда тремя путями:
 *  1. «＋ Книга» — системный пикер одного файла (SAF, вечный доступ);
 *  2. «📁 Выбрать папку» — пользователь указывает папку (SAF-дерево),
 *     она запоминается и сканируется автоматически при каждом открытии;
 *  3. «Открыть с помощью» из файлового менеджера (msg748): системный VIEW/SEND
 *     с поддерживаемым файлом — как если бы файл выбрали через «＋ Книга».
 *
 * Позиция, статус и сортировки хранятся в [BookStore].
 */
class LibraryActivity(private val act: SectionActivity) {

    private lateinit var binding: ActivityLibraryBinding

    // Страница живёт В СВОЁМ окне-секции SectionActivity (редизайн msg1676+:
    // нижних вкладок нет — Библиотека это дом, корневое окно задачи). У
    // страницы нет своего Activity — все службы (контекст, запуск окон,
    // пикеры файлов, диалоги) идут через окно [act]. Открытие Каталога и
    // Настроек поверх полки не пересоздаёт страницу: состояние полки (скролл,
    // фильтр) живёт здесь всё время жизни окна-дома.
    private val contentResolver get() = act.contentResolver
    private val packageName get() = act.packageName
    private val theme get() = act.theme

    private fun getString(resId: Int, vararg formatArgs: Any): String =
        act.getString(resId, *formatArgs)

    /** Склонение по числу книг (msg5947): «1 книга / 2 книги / 5 книг». Первый
     *  аргумент подстановки — само число, дальше идут остальные (%2$s и т.д.).
     *  Через [qtyPlural]: опечатка в ресурсной строке не должна ронять полку. */
    private fun plurals(resId: Int, count: Int, vararg formatArgs: Any): String =
        act.qtyPlural(resId, count, *formatArgs)

    private fun getDrawable(id: Int): Drawable? = AppCompatResources.getDrawable(act, id)
    private fun runOnUiThread(block: () -> Unit) = act.runOnUiThread(block)
    private fun startActivity(intent: Intent) = act.startActivity(intent)

    private val prefs by lazy { act.getSharedPreferences("reader", Context.MODE_PRIVATE) }
    private var sortMode = SORT_TITLE
    // msg2713/2717: кэш размеров файлов для сортировки «по размеру» (см. fileSizeBytes).
    private val fileSizeCache = HashMap<String, Long>()

    // msg748: запуск «Открыть с помощью» (файл прислан снаружи). В этом случае
    // авто-открытие последней книги при старте не срабатывает — открываем файл.
    private var launchWasExternal = false

    // 30.09.2026: про выключенный «Доступ ко всем файлам» говорим один раз за
    // запуск — иначе фраза звучала бы при каждом открытии полки.
    private var accessMissingTold = false

    // 07.11.2026: о неоткрывающейся папке книг спрашиваем один раз за показ
    // полки — иначе окно выскакивало бы при каждом возврате из книги.
    private var folderAskShown = false

    // Фильтр списка по статусу (msg643): 0..2 — конкретный статус из
    // BookRecord, FILTER_ALL — показывать всё, FILTER_FAV — избранное (msg2555).
    // Выбранный фильтр помним в prefs.
    private var filterMode = FILTER_ALL

    /** Текущий список полки из последнего refresh() — по нему ищем строку книги
     *  для возврата фокуса (msg1468). */
    private var shownRecords: List<BookRecord> = emptyList()

    /** Есть ли книга, в которую реально ведёт кнопка «Открыть книгу…» (msg3206).
     *  Кнопка теперь всегда видима и активна — отдельно помним, есть ли цель,
     *  чтобы фокус-фолбэк (focusFirstBookArrival) не сажал на кнопку-пустышку,
     *  когда открытых книг нет: там полезнее «⋮ Ещё» (добавить книгу). */
    private var continueHasTarget = false

    /** Собрана ли полка хоть раз на ЭТОМ экземпляре страницы. L1b (msg1565)
     *  «не трогай полку под ридером» корректен только когда полка уже построена:
     *  после холодного старта с авто-открытием книги полка могла ещё не собраться
     *  (msg1585: «библиотека пустая») — refresh() пропускать нельзя. */
    private var shelfReady = false

    /** Фокус после выхода из книги уже перенесён (28.09.2026). Перенос зовётся и
     *  из колбэка Activity Result, и из resume() — засечка не даёт перенести
     *  дважды: TalkBack объявляет каждое наше событие переноса. */
    private var readerFocusDone = false

    /**
     * Читалку запускаем через Activity Result (28.09.2026), а не простым
     * startActivity: так известен точный момент возврата, и фокус ставим сразу,
     * не гадая по onResume и не надеясь на снимки через полсекунды.
     */
    private val readerLauncher = act.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        Diag.log(act, "focus", "читалка закрылась (результат ${res.resultCode})")
        // Полка собрана — переносим фокус здесь же. Не собрана — это сделает
        // обычный путь resume(): он сначала построит полку.
        if (shelfReady) focusReadBook()
    }
    // msg1739: холодный старт — авто-открытие отложено до показа полки; защита от
    // повторного планирования, если resume() придёт в это окно ещё раз.
    private var coldAutoOpenPending = false

    // Копирование книги, открытой снаружи (30.09.2026): пока идёт — второй раз
    // не запускаем; если ждём «Доступ ко всем файлам» — помним, что повторить.
    private var importBusy = false
    private var pendingImport: Pair<Uri, String>? = null

    // Вид полки (msg646/649): список (полные строки) или сетка (текстовые
    // карточки, без обложек). Помним выбор между запусками.
    private var viewMode = BookAdapter.VIEW_LIST

    // Построенные вкладки-фильтры: подписи и полоски-индикаторы (стиль общий
    // с нижними вкладками — TabNav.styleTab). Набор, порядок и видимость
    // читаются из prefs (#97): их задаёт экран «Вкладки библиотеки» в Настройках.
    private val filterLabels = ArrayList<TextView>()
    private val filterInds = ArrayList<View>()
    private var currentTabModes: List<Int> = emptyList()

    // Обложки карточек-сетки (23.09.2026, просьба Сергея: «как в FBReader»).
    // ЛЕНИВО, и только так: страница создаётся прямо в конструкторе окна
    // (LibraryWindowActivity: `private val library = LibraryActivity(this)`), а в
    // этот момент у Activity ещё НЕТ базового контекста — обращение к
    // act.applicationContext падает с NullPointerException, и приложение не
    // запускается вовсе. Так и случилось в 0.4.57: стек
    // LibraryActivity.<init>(LibraryActivity.kt:115) ← LibraryWindowActivity.<init>.
    // Размер тоже считаем лениво: dp() читает act.resources.
    private val covers by lazy {
        BookCovers(act.applicationContext, coverCardWidthPx(), coverCardHeightPx())
    }

    // Адаптер — тоже лениво: он берёт [covers], а та не должна создаваться раньше
    // времени. Оба поля нужны только внутри методов (build/resume/refresh), а те
    // зовутся уже после attachBaseContext.
    private val adapter by lazy {
        BookAdapter(
            rowText = { rec, number -> rowText(rec, number) },
            onBookClick = { rec -> openReader(rec) },
            onBookLongClick = { rec -> showBookMenu(rec) },
            // Карточка-сетка: говорим название и автора — то, что видно на карточке.
            cardText = { rec, number -> cardText(rec, number) },
            covers = covers,
            // Цифра прочитанного в углу обложки (только для глаз).
            progress = { rec -> coverPercent(rec) },
            // msg7003: те же поступки, что в меню долгого нажатия, — в меню
            // TalkBack, пункт «Действия». Кто не может удержать палец, добирается сюда.
            rowActions = { rec -> bookRowActions(rec) },
            // ——— сворачиваемые серии (16.12.2026, просьба Сержа) ———
            headerText = { h -> seriesHeaderText(h) },
            onHeaderToggle = { h, want -> toggleSeries(h, want) },
            onHeaderLongClick = { h -> showSeriesMenu(h) },
            headerActions = { h -> seriesRowActions(h) },
            labelOpen = { getString(R.string.series_open_all_short) },
            labelClose = { getString(R.string.series_close_all_short) },
        )
    }

    /** Собирать ли серии в сворачиваемые группы (16.12.2026). Галочка живёт в
     *  настройках («Библиотека и скачанные»), включена по умолчанию: группировка
     *  меняет порядок показа, и человеку должно быть куда вернуться одним касанием,
     *  если ей не понравилось. */
    private fun seriesGrouping(): Boolean =
        prefs.getBoolean(KEY_LIB_SERIES_GROUPS, true)

    /** Последний список книг, отданный полке — по нему пересобираем строки при
     *  разворачивании серии, НЕ прогоняя заново склейку дублей и скан (тяжело и
     *  ни к чему: книг на экране не прибавилось). */
    private var lastSorted: List<BookRecord> = emptyList()
    /** Какой вид списка сейчас на экране: группы или плоский — по нему видно, что
     *  галочку в настройках переключили, пока полка стояла за окном. */
    private var renderedGrouping = false

    /** Строки, которые сейчас на полке (книги и заголовки серий) — ТОТ ЖЕ список,
     *  что отдан адаптеру в [rebuildShelf], поэтому индекс элемента равен позиции в
     *  `RecyclerView`. Держится ради одного вопроса: в какой серии стоит фокус
     *  диктора, когда человек нажимает «назад» (20.12.2026, просьба Сержа). */
    private var shelfRows: List<ShelfItem> = emptyList()
    /** Сколько строк-диагностики ещё можно написать в журнал на ЭТУ сборку полки
     *  (18.12.2026, жалоба тестера на 5000 книгах): см. [progressText]. Счётчик
     *  обнуляется в [rebuildShelf], поэтому на маленькой полке пишутся все строки,
     *  а на огромной — только первые, и прокрутка списка не упирается в диск. */
    private var rowLogLeft = ROW_LOG_BUDGET
    /** Ключи групп с последней пересборки полки (18.12.2026). «Развернуть все»
     *  обязан писать ровно те же ключи, по которым группа собирается: с 17.12
     *  ключом может быть адрес ленты серии, и тогда прежний подсчёт «автор + имя»
     *  дал бы молчаливое «развернул не то». Источник один — [shelfDerivedData],
     *  там же, где собираются строки. */
    private val lastGroupKeys: Map<BookRecord, String> get() = shelfDerivedData().keys

    /** Всё, что полка считает по сериям, — ОДИН раз, а не на каждый вопрос
     *  (18.12.2026, жалоба тестера: «после обновления библиотека грузится
     *  дольше», записей у него около двух тысяч).
     *
     *  Замер по этой жалобе показал, что сборка групп стоила ~980 мс на показ
     *  полки: ключи пересчитывались пять раз подряд (`countOf` для журнала,
     *  `groupKeys`, `seriesTotals` и `readingSeries`, каждый со своим обходом
     *  реестра, и сама сборка строк), а меню серии зовало `groupKeyOf` для каждой
     *  книги — то есть пересчитывало полку заново на каждую строку.
     *
     *  Кэш держим на сам список записей: [BookStore] после любой правки реестра
     *  отдаёт НОВЫЙ объект списка, поэтому сверка по ссылке (`===`) замечает и
     *  добавление книги, и склейку дублей, и удаление. Второй признак — папка
     *  книг: по ней путь книги отличает серию от папки автора, и её смена в
     *  настройках тоже обязана сбросить счёт. */
    private var shelfDerived: ShelfGroups.Derived? = null
    private var shelfDerivedFrom: List<BookRecord>? = null
    private var shelfDerivedRoot: String? = null

    /** Результат трёх склеек дублей последнего ПОКАЗА полки (18.12.2026, см.
     *  [refresh]): на неизменённом реестре они дают ровно тот же список, а стоят
     *  полный проход по всем записям плюс канонические пути файлов. */
    private var shelfMerged: List<BookRecord>? = null
    private var shelfMergedFrom: List<BookRecord>? = null

    private fun shelfDerivedData(): ShelfGroups.Derived {
        val all = BookStore.all(act)
        val root = booksRootForGroups()
        shelfDerived?.let {
            if (shelfDerivedFrom === all && shelfDerivedRoot == root) return it
        }
        val t = SystemClock.elapsedRealtime()
        val d = ShelfGroups.derive(all, root)
        // Строка в журнале нужна, чтобы по присланному логу видеть: полка
        // пересчитывается редко (возврат из книги с новой записью), а не на
        // каждом тапе, и сколько это стоит.
        Diag.log(
            act, "shelf",
            "серии пересчитаны: записей ${all.size}, групп ${d.totals.size} " +
                "за ${SystemClock.elapsedRealtime() - t} мс",
        )
        shelfDerived = d
        shelfDerivedFrom = all
        shelfDerivedRoot = root
        return d
    }

    /** Что написано в заголовке серии: название и подстрока «автор · 4 книги ·
     *  читаю книгу 2». Счёт — по текущему списку (вкладка «Читаю» показывает
     *  только начатые книги, и число обязано совпадать с тем, что человек найдёт
     *  внутри). */
    private fun seriesHeaderText(h: ShelfItem.Header): Pair<String, String> {
        val parts = ArrayList<String>()
        h.author?.let { parts.add(it) }
        parts.add(plurals(R.plurals.series_books, h.count))
        // Раз на этой вкладке видно меньше, чем живёт в серии, — говорим и полное
        // число: иначе «2 книги» на «Новых» расходится с тремя на полке.
        if (h.totalAll > h.count) {
            parts.add(
                "всего " + plurals(R.plurals.series_books, h.totalAll)
            )
        }
        val reading = h.readingNumber
        if (reading != null) parts.add(getString(R.string.series_head_reading, reading))
        else parts.add(getString(R.string.series_head_none))
        return h.name to parts.joinToString(" · ")
    }

    /** Развернуть или свернуть серию. Состояние запоминается: возврат из читалки
     *  и следующее открытие полки должны показать список так, как человек его
     *  оставил. */
    private fun toggleSeries(h: ShelfItem.Header, want: Boolean) {
        if (want == h.expanded) return
        ShelfGroups.setExpanded(prefs, h.key, want)
        rebuildShelf()
        Vibra.confirm(act)
        val count = plurals(R.plurals.series_books, h.count)
        binding.bookList.showStatus(
            getString(if (want) R.string.series_open_said else R.string.series_close_said, count)
        )
        Diag.log(act, "shelf", "серия «${h.name}»: ${if (want) "развернута" else "свернута"}, $count")
    }

    /** Действия заголовка в меню TalkBack «Действия» — те же, что в долгом нажатии. */
    private fun seriesRowActions(h: ShelfItem.Header): List<Pair<String, () -> Unit>> = listOf(
        getString(if (h.expanded) R.string.series_close_all_one else R.string.series_open_all_one)
            to { toggleSeries(h, !h.expanded) },
        getString(R.string.series_open_all) to { setAllSeriesExpanded(true) },
        getString(R.string.series_close_all) to { setAllSeriesExpanded(false) },
    ) + seriesFillActions(h) + listOf(
        getString(R.string.series_remove_all) to { confirmSeries(h, withFiles = false) },
        getString(R.string.series_delete_files) to { confirmSeries(h, withFiles = true) },
    )

    /** Два пункта про недостающее и один про память журнала: Dangerous-действия
     *  остаются последними, поэтому они вставляются до удаления. */
    private fun seriesFillActions(h: ShelfItem.Header): List<Pair<String, () -> Unit>> {
        val out = ArrayList<Pair<String, () -> Unit>>()
        val feed = seriesFeed(h)
        if (feed != null) {
            out.add(getString(R.string.series_refill) to { refillSeries(h.name, feed) })
        } else {
            out.add(getString(R.string.series_find_catalog) to { findSeriesInCatalog(h.name) })
        }
        if (seriesReadCount(h) > 0) {
            out.add(getString(R.string.series_forget_read) to { forgetSeriesRead(h) })
        }
        return out
    }

    /** Ключ группы одной записи — ТОТ ЖЕ, что строит полка (со слиянием анонимных
     *  книг). Свои `keyFor` здесь запрещены: удаление и докачка обязаны брать ровно
     *  те книги, что показал заголовок. Спрашивается из готового пересчёта, а не
     *  новым обходом реестра (18.12.2026, жалоба на долгую загрузку полки). */
    private fun groupKeyOf(rec: BookRecord): String? = shelfDerivedData().keys[rec]

    /** Лента серии, если книгу качали из неё пачкой (16.12.2026). Иначе null — и
     *  полка предлагает найти серию в каталоге руками. Берётся из кэша
     *  [shelfFeedOf], а не новым перебором реестра: меню заголовка строится на
     *  КАЖДУЮ привязанную строку списка (см. там же про причину). */
    private fun seriesFeed(h: ShelfItem.Header): String? = shelfFeedOf(h.key)

    /** Сколько книг этой серии журнал помнит как «читал и убрал». */
    private fun seriesReadCount(h: ShelfItem.Header): Int =
        RemovedLog.readOfSeries(act, h.name).size

    /** Ленты серий по ключу группы — ОДИН проход по реестру, а не по одному на
     *  каждую строку экрана (18.12.2026, жалоба тестера «полка падает» на пяти
     *  тысячах книг). Прежний `seriesFeed` и `seriesBookAction` перебирали ВЕСЬ
     *  реестр прямо из привязки строки (`headerActions`/`rowActions` зовутся в
     *  onBindViewHolder): на полке из 5000 книг это 5000 поисков по 5000 записей
     *  на каждый круг прокрутки, то есть главный поток выключался на секунды и
     *  диктор не успевал ответить системе. Кэш живёт, пока живёт тот же
     *  [ShelfGroups.Derived]: реестр изменился — пересчитаем заново. */
    private var shelfFeeds: Map<String, String>? = null
    private var shelfFeedsFrom: ShelfGroups.Derived? = null

    private fun shelfFeedOf(key: String?): String? {
        if (key == null) return null
        val d = shelfDerivedData()
        shelfFeeds?.let { if (shelfFeedsFrom === d) return it[key] }
        val map = HashMap<String, String>()
        for (r in BookStore.all(act)) {
            val feed = r.seriesFeed
            if (feed.isNullOrBlank()) continue
            val k = d.keys[r] ?: continue
            if (!map.containsKey(k)) map[k] = feed
        }
        shelfFeeds = map
        shelfFeedsFrom = d
        return map[key]
    }

    /** Докачать недостающие: та же пачка, что и из каталога, но со снятием того,
     *  что человек уже читал и убрал ([RemovedLog]) — иначе докачка молча вернула
     *  бы прочитанное на полку. */
    private fun refillSeries(name: String, feed: String) {
        DownloadService.startBatch(act, feed, name, "series", skipRead = true)
        binding.bookList.showStatus(getString(R.string.series_refill_started, name))
        Diag.log(act, "shelf", "серия «$name»: докачка с ленты $feed")
    }

    /** Серии в записях нет (книгу добавили файлом или скачали по одной): идём
     *  искать в каталог, и каталог сам введёт имя серии в поиск. */
    private fun findSeriesInCatalog(name: String) {
        Diag.log(act, "shelf", "серия «$name»: лента не известна, открываем поиск в каталоге")
        startActivity(
            Intent(act, CatalogWindowActivity::class.java)
                .putExtra(CatalogActivity.EXTRA_SERIES_QUERY, name)
        )
    }

    /** Забыть, что книги этой серии читались: чтобы докачка снова их предложила. */
    private fun forgetSeriesRead(h: ShelfItem.Header) {
        val n = seriesReadCount(h)
        RemovedLog.forgetSeries(act, h.name)
        binding.bookList.showStatus(getString(R.string.series_forgotten, n))
        Diag.log(act, "shelf", "серия «${h.name}»: память убранного очищена, записей $n")
    }

    /** Развернуть или свернуть СРАЗУ ВСЕ серии — нужно, когда человек хочет
     *  обойти полку целиком, а не тыкать в каждую группу. */
    private fun setAllSeriesExpanded(on: Boolean) {
        // Те же ключи, по которым полка собрала группы (см. lastGroupKeys).
        val keys = lastGroupKeys.values.filter { it != ShelfGroups.KEY_NONE }.toSet()
        prefs.edit {
            putStringSet(ShelfGroups.KEY_EXPANDED, if (on) keys else emptySet())
        }
        rebuildShelf()
        binding.bookList.showStatus(
            getString(if (on) R.string.series_all_opened else R.string.series_all_closed)
        )
    }

    /** Путь папки книг — нужен, чтобы не спутать саму папку книг с папкой серии. */
    private fun booksRootForGroups(): String? =
        prefs.getString(LibraryActivity.KEY_TREE, null)?.let { lastSegmentOf(it) }

    private fun lastSegmentOf(tree: String): String? = runCatching {
        tree.toUri().lastPathSegment?.split('/')?.lastOrNull()
    }.getOrNull()

    /** Долгое нажатие на заголовке серии. Список строится из тех же действий, что и
     *  меню TalkBack «Действия» ([seriesRowActions]) — расходиться им нельзя, это то
     *  же правило, что у меню книги (msg7003). */
    private fun showSeriesMenu(h: ShelfItem.Header) {
        val acts = seriesRowActions(h)
        MaterialAlertDialogBuilder(act)
            .setTitle(getString(R.string.series_menu_title, h.name))
            .setItems(acts.map { it.first }.toTypedArray()) { _, which ->
                acts.getOrNull(which)?.second?.invoke()
            }
            .show()
    }

    /** Подтверждение на всю серию сразу: окно говорит ЧИСЛО книг, потому что
     *  удалять молча семь файлов нельзя, а семь отдельных подтверждений — шум.
     *
     *  16.12.2026 (жалоба Сержа «удалило две книги, а читаемую нет»): группа
     *  считается по текущему списку, и на вкладке «Новые» в неё попадают только
     *  новые книги — начатая лежит на «Читаю» и в группу этой вкладки не входит.
     *  Раньше окно молча убирало только показанные, и это выглядело как поломка.
     *  Теперь окно знает размер всей серии: основное действие убирает серию
     *  целиком, «Только эти» — лишь показанные на этой вкладке. */
    private fun confirmSeries(h: ShelfItem.Header, withFiles: Boolean) {
        val here = plurals(R.plurals.series_books, h.count)
        val more = h.totalAll > h.count
        val whole = plurals(R.plurals.series_books, h.totalAll)
        val base = getString(
            if (withFiles) R.string.series_delete_ask else R.string.series_remove_ask,
            h.name, here,
        )
        val msg = if (more) base + "\n" + getString(R.string.series_ask_more, whole) else base
        val builder = MaterialAlertDialogBuilder(act)
            .setTitle(if (withFiles) R.string.series_delete_title else R.string.series_remove_title)
            .setMessage(msg)
            .setPositiveButton(if (withFiles) R.string.book_delete_yes else R.string.unshelf_yes) { _, _ ->
                removeSeries(h, withFiles, wholeSeries = true)
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
        if (more) {
            builder.setNeutralButton(getString(R.string.series_ask_here, here)) { _, _ ->
                removeSeries(h, withFiles, wholeSeries = false)
            }
        }
        builder.show()
    }

    /** Убрать (или удалить с файлами) книги серии. Каждая идёт тем же путём, что и
     *  из меню отдельной строки, — чтобы запись, место чтения, метка для
     *  синхронизации и чистка пустых папок не разошлись. [wholeSeries] — брать всю
     *  серию по полке целиком, а не только показанные на этой вкладке. Полку
     *  пересобираем один раз в конце. */
    private fun removeSeries(h: ShelfItem.Header, withFiles: Boolean, wholeSeries: Boolean) {
        val targets: List<BookRecord> = if (wholeSeries) {
            BookStore.all(act).filter { groupKeyOf(it) == h.key }
        } else {
            h.books.map { it.rec }
        }
        // Читалку закрываем только если её книга уходит с полки: иначе окно висит
        // над книгой, которой больше нет, а «Открыть книгу» зовёт удалённый файл.
        val open = ReaderEngine.currentUri
        if (open != null && targets.any { it.uri == open }) {
            ReaderEngine.close()
            Diag.log(act, "shelf", "серия «${h.name}»: читалка закрыта, её книга уходит с полки")
        }
        var removed = 0
        var files = 0
        var failed: String? = null
        // Весь цикл — пачкой (18.12.2026, жалоба тестера «полка падает» на 5000
        // книгах): раньше каждая снятая книга перезаписывала ВЕСЬ `library.json`.
        // Замер на эмуляторе: 240 мс на книгу, серия из 68 книг вешала главную
        // нитку на ~16 с — это и есть «падение» с «App isn't responding» после
        // «удалить серию». Файлы на диске и метки — по-прежнему по одной книге,
        // меняется только частота обращения к реестру, к настройкам скана и к памяти
        // убранного: по одному разу на пачку (см. [shelfBatch]).
        shelfBatch {
            for (rec in targets) {
                val o = runCatching { removeBook(rec, withFiles) }.getOrNull()
                if (o == null || !o.removed) {
                    failed = failed ?: rec.displayTitle
                    continue
                }
                removed++
                if (o.fileGone) files++
            }
        }
        Diag.log(
            act, "shelf",
            "серия «${h.name}»: ${if (withFiles) "удалено" else "убрано с полки"} книг $removed из ${targets.size}" +
                (if (files > 0) ", файлов $files" else "") +
                (failed?.let { ", не вышло с «$it»" } ?: "")
        )
        if (removed == 0) {
            Vibra.error(act)
            toast(getString(R.string.series_remove_failed))
        } else {
            Vibra.confirm(act)
            toast(getString(R.string.series_deleted_done, removed, files))
        }
        refresh()
    }

    /** Действия строки книги для меню TalkBack, пункт «Действия» (0.4.83, msg7003):
     *  ровно то же, что в меню долгого нажатия ([showBookMenu]), теми же
     *  функциями — расходиться им нельзя. 29.09.2026 порядок тоже общий:
     *  «Информация о книге» первой. */
    private fun bookRowActions(rec: BookRecord): List<Pair<String, () -> Unit>> {
        val finished = rec.status == BookRecord.STATUS_FINISHED
        val head = listOf(
            getString(R.string.library_menu_info) to { showBookInfo(rec) },
            getString(R.string.library_menu_share) to { shareBook(rec) },
            getString(if (rec.favorite) R.string.library_menu_unfav else R.string.library_menu_fav)
                to { toggleFavorite(rec) },
            getString(R.string.library_menu_rename) to { renameBook(rec) },
            getString(if (finished) R.string.library_menu_unfinish else R.string.library_menu_finish)
                to { toggleFinished(rec, finished) },
        )
        // 17.12.2026 (Серж: «скачал одну книгу серии — пункта докачать не было»):
        // пока в серии одна книга, заголовка группы нет, и точка входа обязана жить
        // на самой книге. Опасные пункты остаются последними.
        return head + seriesBookAction(rec) + listOf(
            // 23.11.2026, просьба Сержа: «можно добавить пункт — из библиотеки
            // убрать». Перед «Удалить» — чтобы опасное осталось последним.
            getString(R.string.library_menu_unshelve) to { confirmUnshelve(rec) },
            getString(R.string.library_menu_delete) to { confirmDelete(rec) },
        )
    }

    /** Пункт про серию в меню ОДНОЙ книги: докачать, если знаем ленту, или найти
     *  серию в каталоге, если книга пришла файлом и ленту не помнит. Ленту берём из
     *  кэша [shelfFeedOf] — меню строится на каждую привязанную строку полки, и
     *  прежний перебор всего реестра внутри неё на пяти тысячах книг вешал главный
     *  поток прямо во время прокрутки (18.12.2026, жалоба тестера). */
    private fun seriesBookAction(rec: BookRecord): List<Pair<String, () -> Unit>> {
        val name = Series.nameOf(rec, booksRootForGroups()) ?: return emptyList()
        val feed = rec.seriesFeed?.takeIf { it.isNotBlank() } ?: shelfFeedOf(groupKeyOf(rec))
        return if (feed != null) {
            listOf(getString(R.string.series_book_refill, name) to { refillSeries(name, feed) })
        } else {
            listOf(getString(R.string.series_book_find, name) to { findSeriesInCatalog(name) })
        }
    }

    // 19.11.2026 (просьба Сержа): вкладка «Файлы» — менеджер папок, живёт в
    // [FileBrowser]. Полка даёт ему свой список и свои же пути открытия
    // (openReader/addAndOpen/меню книги), чтобы поведение строки книги ни чем
    // не расходилось: файл, найденный менеджером, открывается ровно той же
    // дорогой, что строка полки.
    private val browser by lazy { FileBrowser(act, this, binding.bookList, binding.tvEmpty) }

    /** Вкладку «Файлы» только что открыли переключением (или при первом показе
     *  окна): при следующем refresh() менеджер сам войдёт в свою папку и
     *  попробует встать на последнюю читаемую книгу. */
    private var filesJustEntered = true

    // ——— узкие двери для менеджера: те же функции полки, без дублирования ———

    internal fun openReaderViaBrowser(rec: BookRecord) = openReader(rec)
    internal fun openNewFileViaBrowser(uri: Uri, name: String) = addAndOpen(uri, name)
    internal fun bookMenuViaBrowser(rec: BookRecord, extra: Pair<String, () -> Unit>? = null) =
        showBookMenu(rec, extra)
    internal fun bookRowActionsViaBrowser(rec: BookRecord): List<Pair<String, () -> Unit>> =
        bookRowActions(rec)
    internal fun currentFilterMode(): Int = filterMode
    internal fun treeUri(): String? = prefs.getString(KEY_TREE, null)
    internal fun openSystemFileViaBrowser() {
        act.openDocPicker(arrayOf("*/*")) { uri -> if (uri != null) onBookPicked(uri) }
    }

    /** Массовое добавление из менеджера (20.11.2026): завести файл в библиотеку
     *  ровно так же, как его заводит скан папки, — то же чтение метаданных, те же
     *  серия и аннотация. Дверь одна на скан и менеджер: второй копий правил
     *  быть не должно. Вернёт false, если запись с таким адресом уже есть.
     *  Дубль по реальному пути (тот же файл под другим адресом) менеджер
     *  отсеивает сам ОДНИМ проходом по полке: проверять путь на каждом файле —
     *  квадрат по размеру библиотеки, три тысячи файлов стояли бы минутами. */
    internal fun addFoundFileToShelf(uriStr: String, name: String): Boolean {
        if (BookStore.byUri(act, uriStr) != null) return false
        val uri = runCatching { uriStr.toUri() }.getOrNull() ?: return false
        val meta = if (needsBookMeta(name)) readMeta(uri, name) else null
        BookStore.upsert(act, BookRecord(
            uri = uriStr,
            name = name,
            title = meta?.title?.takeIf { BookRecord.usableTitle(it) },
            author = meta?.author,
            annotation = if (meta != null && canHaveFileAnnotation(name)) {
                meta.annotation ?: ""
            } else {
                null
            },
            series = if (meta != null && BookParser.canCarrySeries(name)) meta.series ?: "" else null,
            seriesNo = if (meta != null && BookParser.canCarrySeries(name)) meta.seriesNo else null,
            addedAt = System.currentTimeMillis(),
        ))
        return true
    }

    /** «Сделать эту папку папкой книг» из менеджера: системный выбор, открытый
     *  сразу внутри этой папки. Дальше — обычная дорога полки ([onFolderPicked]:
     *  вечный грант, запомнить, сканировать). Старые записи НЕ трогаем: они
     *  живые, их файлы никуда не делись. */
    internal fun openBooksFolderPicker(initial: Uri?) {
        act.openTreePicker(initial) { tree -> if (tree != null) onFolderPicked(tree) }
    }

    /** Файл для менеджера показываем только книжный. Одно место на полку и
     *  «Файлы»: расширение поддержано — значит, и скан его добавит, и
     *  менеджер покажет. */
    internal fun supportedFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".fb2") || lower.endsWith(".txt") ||
            lower.endsWith(".zip") || lower.endsWith(".xml") || lower.endsWith(".epub") ||
            lower.endsWith(".pdf") || lower.endsWith(".docx") || lower.endsWith(".odt") ||
            lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")
    }

    /** Построить полку в контейнере [container] хоста. Зовётся один раз при
     *  создании хоста; страница остаётся живой всё время, переключение вкладок
     *  её не пересоздаёт. [intent] — интент, с которым запущен хост (для msg748
     *  «Открыть с помощью» из файлового менеджера). */
    fun build(container: ViewGroup, intent: Intent?) {
        binding = ActivityLibraryBinding.inflate(act.layoutInflater)
        binding.tvTitle.markAccessibilityHeading()
        container.addView(binding.root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // msg748: запуск по файлу из файлового менеджера («Открыть с помощью»).
        // Обрабатываем до сборки экрана — файл сразу уходит в библиотеку/читалку.
        handleExternalOpen(intent)

        // msg2713/2717: фильтр читаем раньше сортировки — у каждой вкладки своя
        // запомненная сортировка (ключ sort_tab_<mode>), и активный фильтр нужен,
        // чтобы знать, какую именно.
        filterMode = prefs.getInt(KEY_LIB_FILTER, FILTER_ALL)
        sortMode = LibraryActivity.tabSort(prefs, filterMode)

        viewMode = if (prefs.getInt(KEY_LIB_VIEW, BookAdapter.VIEW_LIST) == BookAdapter.VIEW_GRID) {
            BookAdapter.VIEW_GRID
        } else {
            BookAdapter.VIEW_LIST
        }
        binding.bookList.setHasFixedSize(true)
        binding.bookList.adapter = adapter
        applyViewMode()

        // msg646/649: в шапке остались «Продолжить» (2/3 ряда) и «⋮» — «Ещё».
        // Все остальные действия (добавить/сканировать/сортировать/вид) живут
        // в меню «Ещё» — короткий ряд не теснится и не перегружен.
        binding.btnLast.setOnClickListener { openLastBook() }
        // msg2723/2730/2738: долгое нажатие «Продолжить» — список недавних книг
        // (быстрый доступ к другим читаемым, без проматывания полки).
        binding.btnLast.setOnLongClickListener {
            Vibra.confirm(act)
            showRecentBooks()
            true
        }
        // Убираем из озвучки «долгое нажатие»: действие есть в меню «Действия».
        A11y.replaceLongPress(binding.btnLast, getString(R.string.recent_books_title)) {
            showRecentBooks()
        }
        // msg2351/2355: кнопка «Каталоги» правее от «Открыть книгу» — быстрый
        // вход в окно каталогов поверх полки (тот же переход, что пункт «⋮»).
        binding.btnCatalogs.setOnClickListener {
            startActivity(Intent(act, CatalogWindowActivity::class.java))
        }
        // msg2723/2730, msg4917: долгое нажатие «Каталоги» — открыть окно сразу
        // с панелью поиска (раньше — с включённым микрофоном: он стартовал поверх
        // речи экранного диктора и ловил её вместо владельца). Каталог сам откроет
        // панель, когда лента готова искать; микрофон — кнопкой рядом.
        binding.btnCatalogs.setOnLongClickListener {
            Vibra.confirm(act)
            startActivity(Intent(act, CatalogWindowActivity::class.java)
                .putExtra(CatalogActivity.EXTRA_VOICE_SEARCH, true))
            true
        }
        // Убираем из озвучки «долгое нажатие»: действие есть в меню «Действия».
        A11y.replaceLongPress(binding.btnCatalogs, getString(R.string.lib_catalogs_long)) {
            startActivity(Intent(act, CatalogWindowActivity::class.java)
                .putExtra(CatalogActivity.EXTRA_VOICE_SEARCH, true))
        }
        binding.btnMore.contentDescription = getString(R.string.lib_more)
        binding.btnMore.setOnClickListener { showMoreMenu() }
        // 19.11.2026: ряд кнопок вкладки «Файлы» (виден только на ней).
        binding.btnFilesJump.setOnClickListener { browser.goToCurrentBook() }
        binding.btnFilesSearch.setOnClickListener { browser.showSearch() }

        // Фильтры по статусу (msg643): верхние вкладки «Читаю / Новые / Дочитано /
        // Все». Выбранный фильтр помним и возвращаемся к нему. Дефолт — «Все»,
        // без умного «Читаю»: авто-скан папки при каждом открытии добавляет книги
        // со статусом «новая», и если бы полка по умолчанию прятала их под «Читаю»,
        // свежие файлы пропадали бы из виду — будто скан не работает.
        buildFilterTabs()
        // 29.10.2026, просьба Сержа: «чтобы горизонтальными свайпами листались
        // верхние табы — все, прочитанные, избранные». Два входа: настоящий
        // горизонтальный свайп по полке/строке вкладок и действия скринридера
        // «прокрутить влево/вправо» (их шлёт жест двумя пальцами). Оба идут через
        // один [switchFilter], поэтому ведут себя одинаково.
        attachFilterSwipes()
        // buildFilterTabs мог скорректировать filterMode (активную вкладку скрыли
        // в настройках) — тогда и сортировку держим от актуального фильтра.
        sortMode = LibraryActivity.tabSort(prefs, filterMode)
        // Чей список сейчас в RecyclerView — книг или файлов (19.11.2026).
        applyListMode()

        // msg559: если доступ в интернет у BookVoice отключён (realme/Oppo —
        // отдельный переключатель «Интернет»), один раз за запуск подсказываем,
        // как вернуть. Системного диалога для интернета нет, поэтому — кнопка
        // на страницу приложения в настройках.
        PermissionNudge.ensureInternet(act)

        // msg4873: уборка папки книг от сирот — в фоне, чтобы не задерживать
        // показ полки (файлов там десятки, но это чужой ввод-вывод).
        Thread { sweepOrphanBooks() }.start()
    }

    /** msg4873: убрать из папки книг файлы, на которые не ссылается ни одна
     *  запись. Файл появляется РАНЬШЕ записи (сначала забираем копию, потом
     *  заводим книгу), поэтому обрыв на середине — выгрузили из памяти, не
     *  доехало сохранение — оставляет копию, которую больше никто не откроет.
     *  Свежие файлы не трогаем: копия могла быть создана только что, а запись
     *  ещё в пути. */
    private fun sweepOrphanBooks() {
        val dir = File(act.filesDir, "books")
        if (!dir.isDirectory) return
        val alive = HashSet<String>()
        BookStore.all(act).forEach { r ->
            val u = runCatching { r.uri.toUri() }.getOrNull()
            if (u?.scheme == "file") u.path?.let { alive.add(File(it).absolutePath) }
        }
        val now = System.currentTimeMillis()
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.absolutePath !in alive && now - f.lastModified() > ORPHAN_AGE_MS) {
                if (f.delete()) removed++
            }
        }
        if (removed > 0) Diag.log(act, "lib", "убрано файлов-сирот в папке книг: $removed")
    }


    /** Полка показана. Окно-дом зовёт это при каждом своём onResume: холодный
     *  старт, возврат из читалки/Каталога/Настроек/пикера. Внутри — бывший
     *  onResume Activity; переключение вкладок больше не поднимает окно, и явного
     *  входа «по вкладке» нет (msg1676+) — сюда всегда возвращаются «снизу». */
    fun resume() {
        // Возврат из системного экрана «Доступ ко всем файлам»: копирование книги
        // снаружи, которое ждало разрешения, повторяем сразу (30.09.2026). Не дал
        // доступа — кладём копию в память приложения, чтобы книга всё равно
        // открылась.
        pendingImport?.let { (uri, name) ->
            pendingImport = null
            if (AllFiles.granted(act)) startImport(uri, name) else startInternalImport(uri, name)
        }
        // Первый показ полки в этом окне = запуск приложения (возвраты из книги
        // и окон-поверх сюда не считаются). Нужен «Что нового» (#18): окошко
        // живёт только в запуск (msg4125), а не при каждом возврате.
        val freshShelf = !shelfReady
        // Сортировку можно поменять на экране настроек — перечитываем её при
        // каждом возврате сюда (в т.ч. из настроек). У вкладки может быть своя
        // (msg2713/2717): фильтр в поле, сортировка — под него.
        sortMode = LibraryActivity.tabSort(prefs, filterMode)
        // Обложки можно выключить в настройках («Библиотека и скачанные») —
        // перечитываем галочку при каждом возврате, как сортировку: окно полки
        // живёт всё время, пока живёт окно-дом, и само о правке не узнает.
        // Адаптер перерисовывается только если значение правда изменилось.
        adapter.coversEnabled = coversEnabled()
        // Синхронизация чтения (msg6046…6078): ставим её здесь, до возврата из
        // ридера ниже, — именно возврат после чтения и есть главный момент, когда
        // место изменилось. Проверка галочки дешёвая, сама работа уходит в фон.
        SyncStore.auto(act)
        // Автообновление (#35, правка 24.12.2026): раньше проверка запускалась
        // только в одной ветке ниже — на возврате из окна-поверх, когда книга не
        // авто-открывается. Кто запускает приложение прямо в книгу (стартовый
        // экран = последняя книга) и не залезает в Настройки, тот не получал
        // проверки НИ РАЗУ за запуск. Теперь зовём на каждом показе полки, до
        // всех возвратов и перехватов: внутри — свои гейты (раз в процесс, раз
        // в день, флажок), сеть в фоне, диалог только когда полка праздная.
        UpdateFlow.auto(act)
        // msg1565/1567 (эксперимент L1b): возврат из ридера. Обычный путь ниже
        // делает refresh() — он пересортирует полку (SORT_LASTREAD поднимает
        // только что читанную книгу наверх) и переиспользует ряды: View, на
        // которой сидел Jieshuo, переезжает или получает другую книгу, и ридер
        // паркуется на вкладку или молчит (0.3.61: «нигде»/соседняя строка).
        // Librera полку под ридером не двигает — и фокус сам возвращается на
        // строку открывавшейся книги. Здесь на возврате из ридера полку НЕ
        // трогаем вовсе (ни refresh, ни скролл, ни перенос фокуса) и наблюдаем,
        // где Jieshuo осядет сам. Снимки двумя задержками: парковка бывает позже
        // 0.6 с (ранний снимок 0.3.61 показывал «нигде» ложно).
        val returnFromReader = pendingBookFocusUri != null
        // L1b применяем только если полка на этом экземпляре уже собрана
        // (shelfReady). Свежий экран после авто-открытия книги при холодном
        // старте ещё пуст — там пропуск refresh() = «библиотека пустая» (msg1585).
        if (returnFromReader && shelfReady) {
            val readUri = pendingBookFocusUri
            pendingBookFocusUri = null
            // 09.10.2026, просьба Сержа: «открываю вторую книгу, выхожу — а она не
            // встала первой, список не пересобирается». Порядок «недавно читанные»
            // держится на `lastOpenedAt`, но пока полку на возврате НЕ пересобирали
            // (эксперимент L1b, msg1565), строка оставалась на старом месте —
            // пересортировки не происходило вовсе. Теперь пересобираем: `refresh()`
            // пересортирует список и обновит проценты, а фокус СТАВИМ САМИ на книгу,
            // из которой вышли, — она уже может стоять первой (для этого и
            // [focusReadBook], а не наблюдение, как в L1b: у Сержа TestMan, наши
            // переносы он выполняет).
            // ОТКАТ: вернуть `refreshRowsInPlace()` и логи L1b — тогда полка снова
            // не двигается, но и книга наверх не встаёт.
            Diag.log(
                act, "focus",
                "L1b: возврат из ридера — пересобираю полку (сортировка $sortMode)",
            )
            refresh()
            val pos = readUri?.let { u -> shownRecords.indexOfFirst { it.uri == u } } ?: -1
            if (pos >= 0) {
                Diag.log(
                    act, "focus",
                    "возврат из книги: она теперь строка ${pos + 1} из ${shownRecords.size}",
                )
            } else {
                Diag.log(act, "focus", "возврат из книги: книги нет в этой вкладке — фокус на заголовок")
            }
            // Пересборка сдвинула ряды — прежний перенос фокуса больше не в силе.
            readerFocusDone = false
            binding.bookList.postDelayed({
                val f = TabNav.focusedNow(binding.root)
                Diag.log(act, "focus", "L1b ИТОГ(+0.6с): фокус на ${f ?: "нигде/неизвестно"}")
            }, 600)
            binding.bookList.postDelayed({
                val f = TabNav.focusedNow(binding.root)
                Diag.log(act, "focus", "L1b ИТОГ(+1.5с): фокус на ${f ?: "нигде/неизвестно"}")
            }, 1500)
            // msg1690: сам по себе возврат оставляет фокус на окне, и TalkBack
            // озвучивает имя приложения, а не экран. Раньше здесь ставили фокус на
            // заголовок «Библиотека»; с 28.09.2026 сначала пробуем саму книгу, из
            // которой вышли, а заголовок остаётся запасным путём (см. focusReadBook).
            focusReadBook(readUri)
            return
        }
        if (returnFromReader) {
            Diag.log(act, "focus", "L1b: возврат из ридера, полка не собрана — строю полку")
        }
        // Авто-скан выбранной папки — в фоне, чтобы новые книги добавлялись
        // даже когда сразу переходим в последнюю книгу. 07.11.2026: раз в показ
        // проверяем, ОТКРЫВАЕТСЯ ли папка вообще — иначе отозванное разрешение
        // выглядело бы тишиной (полка просто не видит новых книг). Проверка идёт
        // в фоне: это запрос к чужому провайдеру, на главном потоке он может
        // подвиснуть.
        val treeNow = treeUri()?.let { runCatching { it.toUri() }.getOrNull() }
        if (treeNow == null && ScanFolders.list(act).isNotEmpty()) {
            //Главной папки нет, но человек добавил свои для сканирования —
            //скан всё равно должен идти (20.11.2026).
            Diag.log(act, "shelf", "папки книг нет, но есть папки для сканирования — сканую их")
            scanInBackground { refresh() }
        } else if (treeNow != null) {
            Thread {
                val reachable = folderReachable(treeNow)
                act.runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    if (reachable) {
                        scanInBackground { refresh() }
                    } else if (!folderAskShown) {
                        folderAskShown = true
                        // 12.11.2026: папка не открылась НИ одним путём. Самая
                        // частая причина после обновления приложения — прошивка
                        // сняла «Доступ ко всем файлам». Тогда ведём прямо на
                        // системный экран этого доступа, а не «выбери папку
                        // заново»: перевыбор папки без этого доступа тоже упрётся.
                        val noAllFiles = !AllFiles.granted(act)
                        val ask = if (noAllFiles) "включить доступ ко всем файлам"
                        else "выбрать папку заново"
                        Diag.log(
                            act, "shelf",
                            "папка книг не открывается ни одним путём: прошу $ask",
                        )
                        if (noAllFiles) {
                            AllFiles.ask(act, getString(R.string.folder_lost_all_files_msg))
                        } else {
                            askRepickFolder(R.string.folder_lost_title, R.string.folder_lost_msg)
                        }
                    }
                }
            }.start()
        }
        // Автобэкап по расписанию (#100): проверяем дешёвым гейтом (частота +
        // когда была последняя копия), тяжёлую запись делаем в фоне.
        maybeAutoBackup()
        // Возврат к последней читаемой книге при показе полки «сверху» (холодный
        // старт, возврат с рабочего стола — хост всегда корень задачи). Возврат
        // из ридера сюда полку не перехватывает: MainActivity ставит suppress
        // перед finish(). Хост не finish'ится — вкладки живут под читалкой (L1b).
        val suppress = suppressNextAutoOpen
        suppressNextAutoOpen = false
        // 07.11.2026 (жалоба тестера и Сержа): «файл пришёл снаружи» — это признак
        // ОДНОГО показа полки, как и suppress. Раньше флаг ставился и НЕ снимался:
        // после первого же открытия книги из проводника («Открыть с помощью»)
        // авто-открытие последней книги умирало до конца жизни процесса — то есть
        // человек с тех пор каждый раз открывал книгу руками.
        val launchExternal = launchWasExternal
        launchWasExternal = false
        Diag.log(act, "focus", "полка показана: авто-открытие ${if (suppress) "подавлено (окно-поверх/ридер закрылись)" else "не подавлено — возможен уход в книгу"}")

        // Запуск «Открыть с помощью» (msg748): внешний файл уже открыт в build(),
        // авто-возврат к последней книге сейчас не нужен — остальное (скан, полка)
        // выполняется как обычно.
        val startPref = prefs.getString(MainActivity.KEY_START, MainActivity.START_LAST)
        // 07.11.2026 (жалобы «последняя книга не открывается сама»): решение о
        // авто-открытии пишем ЦЕЛИКОМ — по одной строке видно, что помешало:
        // подавление, внешний файл или настройка «начинать с полки». Живость
        // адреса здесь НЕ проверяем (это открытие потока, а мы на главном
        // потоке) — про неё скажет ветка ниже.
        val lastForLog = prefs.getString(MainActivity.KEY_URI, null)
        Diag.log(
            act, "focus",
            "авто-открытие: подавление=$suppress, файл снаружи=$launchExternal, " +
                "настройка=$startPref, последняя=${lastForLog ?: "—"}",
        )
        if (!suppress && !launchExternal && startPref == MainActivity.START_LAST) {
            val lastUri = prefs.getString(MainActivity.KEY_URI, null)
            if (lastUri != null && lastBookReadable(lastUri)) {
                if (shelfReady) {
                    // Возврат с рабочего стола: полка уже показана и объявлена —
                    // книгу открываем сразу.
                    openLastBook()
                    return
                }
                // msg1739: холодный старт — полка ещё не построена и не объявлена.
                // Если открыть книгу сразу, окно полки объявится позже label-ом
                // приложения («BookVoice») и перебьёт название книги (у Сергея:
                // «кусочек названия, потом BookVoice»). Даём полке появиться и
                // объявить своё имя (в окне — setTitle «Библиотека»), потом
                // открываем книгу — оба объявления звучат целиком.
                //
                // 11.10.2026: пробовали и по-другому — открывать книгу сразу, без
                // паузы, и обрывать речь полки (`A11y.hush`). Не помогло: диктор
                // называет полку ДВАЖДЫ (при появлении окна и ещё раз, когда книга
                // его перекрывает), и вместо двух объявлений выходило три. Убрать
                // это можно только переделав запуск (полка перестаёт быть корневым
                // окном задачи) — на это Серж не пошёл. Разбор — `docs/HISTORY.md`.
                if (!coldAutoOpenPending) {
                    coldAutoOpenPending = true
                    // msg1853 (0.3.89): «управление мультимедиа» TalkBack объявляет
                    // один раз за процесс — в момент, когда BookVoice впервые рождает
                    // media-сессию. В 0.3.88 карточка рождалась при ОТКРЫТИИ книги —
                    // фраза падала сразу после названия книги. Чтобы система успела
                    // «познакомиться» с сессией ДО названия, рождаем карточку здесь,
                    // на старте: полка только что объявила «Библиотека», книга
                    // откроется через ~0.6с — разовое объявление уходит в стартовую
                    // паузу, а название книги и первое слово приходят чистыми.
                    // (playing=false: книга ещё не читается, карточка — в паузе;
                    // старт чтения переведёт её в PLAYING, не рождая заново.)
                    if (!MediaSessionService.isUp()) {
                        val rec = BookStore.byUri(act, lastUri)
                        MediaSessionService.start(act, rec?.title, playing = false)
                    }
                    Diag.log(act, "focus", "холодный старт: жду имя окна полки, авто-открытие через ~0.6с")
                    // msg1807/1811: на время холодного старта полка — промежуточный
                    // кадр перед книгой: озвучить должно успеться только имя окна
                    // «Библиотека», контент (вкладки, кнопки, список) — нет. Раньше
                    // TalkBack цеплял вкладку («…, вкладка, выбрана»), после их
                    // скрытия — наполненный фоновым сканом список («список, названия
                    // книги»). Прячем от скринридера ВЕСЬ контент полки на время
                    // авто-открытия; пауза 0.6с (была 1.1с) — полка не успевает
                    // озвучиться, имя окна — успевает. Вернём перед открытием книги.
                    suppressShelfA11y(true)
                    binding.root.postDelayed({
                        coldAutoOpenPending = false
                        suppressShelfA11y(false)
                        if (act.isFinishing) return@postDelayed
                        // «Что нового» (#18, msg4113-4141, вариант A): окошко
                        // показывается ДО книги — авто-открытие ждёт «Понятно»
                        // (одноразовая секунда против пропущенной новости).
                        // Вернулось false — окошка нет, открываем как раньше.
                        // Ушёл по кнопке в Telegram — книгу сейчас не открываем:
                        // чтение зазвучало бы за спиной, в чужом приложении; на
                        // возврате полка снова пройдёт холодным стартом и откроет.
                        val whatsNewShown = WhatsNew.showOnLaunch(act) { proceed ->
                            if (proceed) openLastBook()
                        }
                        if (!whatsNewShown) openLastBook()
                    }, 600)
                }
                return
            }
            // Адреса нет или файл по нему не читается — говорим об этом прямо:
            // иначе по журналу не отличить «настройка не та» от «книга мертва».
            Diag.log(
                act, "focus",
                if (lastUri == null) "авто-открытие: последней книги нет (адрес пуст)"
                else "авто-открытие: последняя книга не читается ($lastUri)"
            )
        }
        // msg1807-страховка: сюда приходят только НЕ-холодные показы полки
        // (без отложенного авто-открытия), поэтому скрытие на время холодного
        // старта здесь гарантированно снимается, даже если книга не открылась.
        suppressShelfA11y(false)
        // Вкладки могли изменить в Настройках (#97) — пересобираем при каждом
        // возврате на полку. Если активный фильтр скрыли, buildFilterTabs сам
        // откатится на «Все»/первую видимую.
        buildFilterTabs()
        refresh()
        // msg1468: вернулись на полку — фокус на строку книги, которую открывали
        // (не на первую книгу и не в пустоту). Раньше здесь же был вход по
        // вкладке «Библиотека» с подтверждением и фокусом на первую книгу —
        // вкладок больше нет (msg1676+), остался только возврат «снизу».
        val focusUri = pendingBookFocusUri
        if (focusUri != null) {
            pendingBookFocusUri = null
            focusBookOnShelf(focusUri)
        } else if (shelfReady) {
            // msg1702: вернулись на полку без книги-цели — окно-поверх (Каталог/
            // Настройки/Цитаты) закрылось «назад», pendingBookFocusUri пуст.
            // Полка уже была показана (shelfReady), значит это возврат «сверху»,
            // а не холодный старт, — но TalkBack называет имя приложения, а не
            // экран. Даём имя окна-дома заголовком «Библиотека» (вне списка,
            // как в L1b-ветке возврата из ридера, msg1690), чтобы было слышно,
            // куда вышел. Свежий экран (shelfReady=false) не трогаем.
            // (Автопроверка обновлений отсюда убрана 24.12.2026 — зовётся в
            // начале resume(), на каждом показе полки, см. комментарий там.)
            TabNav.focusHeader(binding.tvTitle)
        }
        // «Что нового» (#18) для запусков БЕЗ авто-открытия книги: последней
        // книги нет, «Открыть с помощью», выбор «всегда начинать с полки».
        // Здесь полка уже собрана и объявлена, окно можно звать через секунду —
        // не накрывая имя окна. Условие «свежая полка» и есть признак запуска;
        // suppress/внешний файл — не запуск, а чужой сценарий.
        if (freshShelf && !suppress && !launchExternal) {
            binding.root.postDelayed({
                if (!act.isFinishing) WhatsNew.showOnLaunch(act) { }
            }, 1000)
        }
    }

    /** msg1453: перенос accessibility-фокуса на первую книгу полки. Полка могла
     *  быть прокручена — сдвигаемся вверх и ждём перерисовку, затем фокусируем
     *  первый видимый ряд (книгу). Раньше звалась при входе на вкладку
     *  «Библиотека»; теперь — запасной путь, когда книга, к которой хотели
     *  вернуться, не нашлась в списке. Пустая полка — падаем на «Продолжить»
     *  (если он доступен), иначе на «⋮ Ещё». */
    private fun focusFirstBookArrival() {
        binding.bookList.scrollToPosition(0)
        binding.bookList.postDelayed({
            for (i in 0 until binding.bookList.childCount) {
                val c = binding.bookList.getChildAt(i)
                if (c.isVisible && c.isFocusable) {
                    TabNav.a11yFocus(c)
                    return@postDelayed
                }
            }
            // btnLast теперь всегда активна (msg3206: не выключаем, иначе
            // скринридер свайпом её не найдёт) — фолбэк выбираем по наличию
            // реальной цели, а не по isEnabled: открытых книг нет — полезнее
            // «⋮ Ещё» (там «Добавить книгу»), чем кнопка-пустышка.
            val btn = if (continueHasTarget) binding.btnLast else binding.btnMore
            TabNav.a11yFocus(btn)
        }, 350)
    }

    /**
     * Фокус после выхода из книги (28.09.2026): на строку ТОЙ книги, из которой
     * вышли. Раньше здесь стоял заголовок «Библиотека» (msg1690) — так делали,
     * чтобы диктор объявлял экран, а не имя приложения. Заголовок остаётся
     * запасным путём: если книги в списке нет (её спрятал фильтр), если строка так
     * и не появилась или если она не приняла перенос.
     *
     * Сам перенос — [TabNav.a11yFocusBook]: публичный вызов переноса, пометка
     * «начальный фокус» на Android 14+ и обрыв речи. Один заход — один перенос:
     * функция зовётся и из колбэка Activity Result, и из resume(), поэтому засечка
     * [readerFocusDone]. Снимки через 0.6 и 1.5 секунды (в resume) показывают в
     * журнале, куда диктор сел в итоге.
     */
    private fun focusReadBook(uri: String? = pendingBookFocusUri) {
        if (readerFocusDone) return
        readerFocusDone = true
        val target = uri ?: prefs.getString(MainActivity.KEY_URI, null)
        // Возврат из книги на вкладке «Файлы» (19.11.2026): строки ищет
        // менеджер — он знает, что книга лежит в этой папке под каким-то из
        // своих адресов.
        if (filterMode == FILTER_FILES) {
            browser.returnToBook(target)
            return
        }
        val idx = target?.let { u -> shownRecords.indexOfFirst { it.uri == u } } ?: -1
        if (idx < 0) {
            Diag.log(act, "focus", "возврат из книги: строки нет в списке — фокус на заголовок")
            TabNav.focusHeader(binding.tvTitle)
            return
        }
        binding.bookList.postDelayed({
            // Ряд за пределами экрана — подводим к нему список. Если он виден,
            // ничего не двигаем: человек возвращается туда, где был.
            val seen = binding.bookList.layoutManager?.findViewByPosition(idx)
            if (seen == null || !seen.isShown) binding.bookList.scrollToPosition(idx)
            binding.bookList.postDelayed({
                val v = binding.bookList.layoutManager?.findViewByPosition(idx)
                if (v != null && v.isShown && TabNav.a11yFocusBook(v)) return@postDelayed
                Diag.log(act, "focus", "возврат из книги: строку перенести не вышло — заголовок")
                TabNav.focusHeader(binding.tvTitle)
            }, 250)
        }, 250)
    }

    /** msg1468/1553 (эксперимент L1): вернуть фокус на строку книги, из которой
     *  вышли из читалки — БЕЗ принудительного переноса. refresh() уже перерисовал
     *  полку; лог 0.3.60 показал: Jieshuo игнорирует наши a11yFocus-события (7 из 8
     *  мимо) и паркуется сам. Если ряд открывавшейся книги уцелел после refresh,
     *  ридер держит на нём фокус сам — наш перенос только сбивает. Здесь скроллим
     *  к ряду (если его нет на экране) и наблюдаем, где фокус осядет, не вмешиваясь.
     *  Книги в списке нет (другой фильтр/сортировка её спрятал) — первая книга,
     *  как при приходе на вкладку. */
    private fun focusBookOnShelf(uri: String) {
        if (filterMode == FILTER_FILES) {
            browser.returnToBook(uri)
            return
        }
        val idx = shownRecords.indexOfFirst { it.uri == uri }
        if (idx < 0) {
            Diag.log(act, "focus", "L1: книга не в списке — естественный возврат")
            focusFirstBookArrival()
            return
        }
        binding.bookList.scrollToPosition(idx)
        binding.bookList.postDelayed({
            val v = binding.bookList.layoutManager?.findViewByPosition(idx)
            if (v != null && v.isVisible && v.isFocusable) {
                Diag.log(act, "focus", "L1: ряд книги на месте, перенос НЕ шлю")
                TabNav.observeFocusSettle(v)
            } else {
                // msg1523: ряд мог быть не раскатан (полка ещё перестраивалась) —
                // повторяем поиск, прежде чем падать на первую книгу.
                binding.bookList.postDelayed({
                    val v2 = binding.bookList.layoutManager?.findViewByPosition(idx)
                    if (v2 != null && v2.isVisible && v2.isFocusable) {
                        Diag.log(act, "focus", "L1: ряд появился позже, перенос НЕ шлю")
                        TabNav.observeFocusSettle(v2)
                    } else {
                        Diag.log(act, "focus", "L1: ряд так и не появился — первая книга")
                        focusFirstBookArrival()
                    }
                }, 400)
            }
        }, 350)
    }

    /** Хост закрывается (полный выход из приложения) — защита «активную вкладку
     *  нельзя скрыть» в Настройках отключается вместе с полкой. */
    fun dispose() {
        if (act.isFinishing) activeFilterMode = FILTER_ALL
        // Запись реестра ушла на свою нитку (см. [BookStore.flush]): при выходе
        // окно дожидается, чтобы последняя правка — место чтения, снятая книга —
        // точно легла на диск, а не осталась в памяти умирающего процесса.
        BookStore.flush(act)
    }

    /** msg1367: «назад» в корне вкладки «Библиотека» сворачивает приложение на
     *  рабочий стол, а не закрывает экран. Вкладки живут в одной задаче — обычный
     *  finish() вернул бы к предыдущей вкладке из стека, а не на рабочий стол.
     *  Полное закрытие — «⋮ → Выход из приложения». moveTaskToBack не гасит
     *  чтение: книга (если звучит) продолжает играть в фоне. */
    /** msg1367: «назад» на полке (окно-дом) сворачивает приложение на рабочий
     *  стол, а не закрывает экран. moveTaskToBack не гасит чтение: книга (если
     *  звучит) продолжает играть в фоне. Полное закрытие —
     *  «⋮ → Выход из приложения». Окно-дом решает, как свернуть, само
     *  (LibraryWindowActivity.rootBack); у окна поверх было бы finish(). */
    fun onBackKey(): Boolean {
        // 19.11.2026 (просьба Сержа): «назад» на вкладке «Файлы» поднимает на
        // уровень выше и НЕ сворачивает приложение. На верхней границе
        // (корень памяти / край папки книг) — обычное поведение полки.
        if (filterMode == FILTER_FILES && browser.onBack()) return true
        // 20.12.2026 (просьба Сержа): «развернул серию, хожу по ней, нажимаю назад —
        // библиотека не должна выходить из приложения, пусть сворачивается текущая
        // серия, в которой фокус». Первый «назад» сворачивает РАЗВЁРНУТУЮ серию под
        // фокусом; когда сворачивать нечего (фокус вне серий или серии уже смяты),
        // работает прежнее правило — свернуть приложение.
        if (collapseFocusedSeries()) return true
        act.rootBack()
        return true
    }

    /** Позиция строки, на которой стоит фокус диктора. Если фокус не пойман (диктор
     *  выключен, или он стоит на панели фильтров) — берём первую полностью видимую
     *  строку: человек почти всегда слушает именно её. */
    private fun focusedRowPosition(): Int {
        val list = binding.bookList
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            val pos = list.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION) continue
            if (child.isAccessibilityFocused || hasAccessibilityFocusedChild(child)) return pos
        }
        val lm = list.layoutManager as? LinearLayoutManager ?: return RecyclerView.NO_POSITION
        val first = lm.findFirstCompletelyVisibleItemPosition()
        return if (first != RecyclerView.NO_POSITION) first else lm.findFirstVisibleItemPosition()
    }

    /** Фокус диктора мог встать НЕ на саму строку, а на текст или кнопку внутри неё:
     *  поднимаемся от ячейки, а не ищем по всему экрану. Обход короткий — глубина
     *  строки полки несколько вьюхов. */
    private fun hasAccessibilityFocusedChild(v: View): Boolean {
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.isAccessibilityFocused || hasAccessibilityFocusedChild(c)) return true
            }
        }
        return false
    }

    /** Свернуть серию, в которой стоит фокус. Возвращает false, если сворачивать
     *  нечего — тогда «назад» идёт по прежнему пути. */
    private fun collapseFocusedSeries(): Boolean {
        if (!renderedGrouping) return false
        val rows = shelfRows
        val pos = focusedRowPosition()
        if (pos == RecyclerView.NO_POSITION || pos >= rows.size) return false
        var at = -1
        for (i in pos downTo 0) {
            if (rows[i] is ShelfItem.Header) {
                at = i
                break
            }
        }
        if (at < 0) return false
        val h = rows[at] as? ShelfItem.Header ?: return false
        if (!h.expanded) return false
        Diag.log(
            act, "shelf",
            "«назад»: фокус на строке $pos, сворачиваю серию «${h.name}» " +
                "(книг ${h.count}, шагов от заголовка ${pos - at})",
        )
        toggleSeries(h, want = false)
        // Фокус — на заголовок свернутой серии: после пересборки списка строки
        // уезжают, и без переноса диктор проваливался бы в начало полки (то же
        // правило, что у возврата из книги — см. focusReadBook).
        focusRowAfterCollapse(at)
        return true
    }

    /** Перенести фокус на строку [pos] (заголовок серии) после сворачивания.
     *  Ряд может оказаться за краком экрана — сначала подводим список к нему.
     *  Перенос через [TabNav.a11yFocusBook]: тот же путь, что возвращает курсор
     *  на полку после выхода из читалки (он обрывает речь и пишет, куда сел). */
    private fun focusRowAfterCollapse(pos: Int) {
        val list = binding.bookList
        (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, 0)
            ?: list.scrollToPosition(pos)
        list.postDelayed({
            val v = list.findViewHolderForAdapterPosition(pos)?.itemView
            if (v == null) {
                Diag.log(act, "focus", "«назад»: строку $pos после сворачивания не нашёл — фокус не перенесён")
            } else {
                TabNav.a11yFocusBook(v)
            }
        }, 350)
    }

    /** Последняя книга открывается автоматически, только если файл ещё на
     *  месте — иначе приложение каждый запуск прыгало бы в ридер с ошибкой.
     *
     *  07.11.2026 (журнал тестера): здесь была СВОЯ копия проверки — «спросить у
     *  провайдера имя документа». Она отвечала «нет» там, где книга читается, и
     *  холодный старт молча уходил на полку вместо книги: по жалобе выходило
     *  «вышел из программы — последняя книга не открывается». Одна проверка на
     *  всё: [BookStore.openable] (он же в открытии записи с полки и в «Продолжить»). */
    private fun lastBookReadable(u: String): Boolean = BookStore.openable(act, u)

    // ---------------- Фильтры по статусу ----------------

    /** Видимые вкладки в порядке из prefs (#97): весь набор [LibraryActivity.TAB_MODES],
     *  отсортированный по сохранённому порядку, без скрытых. Вкладку «Все»
     *  скрыть нельзя, поэтому она всегда в результате. */
    private fun tabModesInOrder(): List<Int> {
        val order = LibraryActivity.tabsOrder(prefs)
        val hidden = LibraryActivity.tabsHidden(prefs)
        val visible = order.filter { it !in hidden }
        return if (FILTER_ALL in visible) visible else visible + FILTER_ALL
    }

    /** Собрать верхние вкладки-фильтры. Каждая — как нижняя вкладка: колонка с
     *  текстом и полоской-индикатором снизу; клик переключает фильтр.
     *  Активный фильтр могли скрыть в Настройках — тогда откатываемся на «Все»
     *  (или первую видимую), чтобы полка не открывалась на несуществующей вкладке.
     *
     *  29.10.2026 (просьба Сержа): подписи В ОДНУ СТРОКУ, ширина — по тексту, ряд
     *  прокручивается вбок (`filterScroll`). Прежде вкладки делили ширину экрана
     *  поровну, и при крупном шрифте «Дочитано» и «Избранное» переносились на
     *  вторую строку — два ряда вкладок. Поэтому здесь `maxLines = 1` и вес 1f
     *  заменён на ширину по содержимому. */
    private fun buildFilterTabs() {
        binding.filterBar.removeAllViews()
        filterLabels.clear()
        filterInds.clear()
        currentTabModes = tabModesInOrder()
        if (filterMode !in currentTabModes) {
            filterMode = if (FILTER_ALL in currentTabModes) FILTER_ALL else currentTabModes.first()
            prefs.edit { putInt(KEY_LIB_FILTER, filterMode) }
        }
        // Что реально показывает полка — для защиты в Настройках (#97).
        activeFilterMode = filterMode
        for (mode in currentTabModes) {
            val label = TextView(act).apply {
                text = getString(LibraryActivity.tabLabelRes(mode))
                textSize = 16f
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                maxLines = 1
                isSingleLine = true
                setPadding(dp(14), 0, dp(14), 0)
                minimumWidth = dp(72)
                background = selectableItemBackground()
            }
            // Полоска-индикатор — обычный View с шириной MATCH_PARENT. Это
            // безопасно ТОЛЬКО пока ряд вкладок не ограничен по ширине: у
            // простого View под AT_MOST «своей» ширины нет, и он отдаёт РОВНО
            // предложенный размер. Так и случилось 03.11.2026: `fillViewport`
            // в activity_library.xml предлагал ряду всю ширину экрана, первая
            // вкладка растягивалась на весь экран, остальные уезжали за край —
            // Серж переключал вкладку свайпом (озвучка была), а наверху ничего
            // не менялось. Поэтому `fillViewport` из разметки убран; если он
            // когда-нибудь вернётся — ширину индикатора придётся задавать
            // явно, а не MATCH_PARENT.
            val ind = View(act)
            val col = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                addView(label, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                ))
                addView(ind, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(3)
                ))
            }
            label.setOnClickListener {
                selectFilter(mode)
            }
            // msg2713/2717: долгое удержание вкладки — сортировка ИМЕННО этой
            // вкладки (своя запомненная, не общая для всей полки).
            label.setOnLongClickListener {
                Vibra.confirm(act)
                showSortDialog(mode)
                true
            }
            binding.filterBar.addView(col, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
            ))
            // 29.10.2026: свайп диктора по самой вкладке («прокрутить влево/
            // вправо») тоже листает вкладки — фокус диктора обычно стоит именно на
            // подписи вкладки, поэтому действие обязано работать отсюда.
            label.accessibilityDelegate = filterSwipeDelegate
            filterLabels.add(label)
            filterInds.add(ind)
        }
        binding.filterBar.accessibilityDelegate = filterSwipeDelegate
        applyFilterTabs()
        // Активная вкладка может оказаться за правым краем (вкладок много или
        // шрифт крупный) — подводим её в видимую часть строки, но БЕЗ переноса
        // фокуса диктора: он остаётся там, где был.
        binding.filterBar.post { scrollSelectedTabIntoView() }
    }

    /** Прокрутить ряд вкладок так, чтобы активная была на виду.
     *
     *  03.11.2026: координаты берём у КОЛОНКИ вкладки (`label.parent`), а не у
     *  самой подписи. Подпись лежит внутри колонки, её `left` всегда 0, и прежняя
     *  арифметика сравнивала ширину подписи с `scrollX` ряда — при прокрученном
     *  ряду это откручивало его в начало. Поэтому раньше «выбранная» вкладка
     *  могла так и остаться за краем, хотя озвучка переключения звучала. */
    private fun scrollSelectedTabIntoView() {
        val idx = currentTabModes.indexOf(filterMode)
        if (idx < 0 || idx >= filterLabels.size) return
        val label = filterLabels[idx]
        val target = label.parent as? View ?: label
        val scroll = binding.filterScroll
        if (scroll.width <= 0 || target.width <= 0) return
        val left = target.left
        val right = target.right
        val view = scroll.scrollX
        val span = scroll.width
        val want = when {
            left < view -> left - dp(8)
            right > view + span -> right - span + dp(8)
            else -> return
        }
        scroll.smoothScrollTo(want.coerceAtLeast(0), 0)
    }

    /** Подсветить активную вкладку-фильтр: текст акцентным цветом, полоска снизу,
     *  озвучка «…, вкладка, выбрана» — тот же стиль, что у нижних вкладок. */
    private fun applyFilterTabs() {
        for (i in currentTabModes.indices) {
            val mode = currentTabModes[i]
            val selected = filterMode == mode
            TabNav.styleTab(filterLabels[i], filterInds[i], selected)
            filterLabels[i].contentDescription = TabNav.tabDesc(
                getString(LibraryActivity.tabLabelRes(mode)), selected
            )
        }
    }

    /** Выбрать вкладку-фильтр: запомнить, подсветить, озвучить и пересобрать полку.
     *  Один вход и для касания, и для свайпа, и для жеста диктора (29.10.2026). */
    private fun selectFilter(mode: Int) {
        val enteredFiles = mode == FILTER_FILES && filterMode != FILTER_FILES
        filterMode = mode
        prefs.edit { putInt(KEY_LIB_FILTER, mode) }
        activeFilterMode = mode
        applyFilterTabs()
        filterLabels.getOrNull(currentTabModes.indexOf(mode))?.showStatus(
            TabNav.tabDesc(getString(LibraryActivity.tabLabelRes(mode)), true)
        )
        if (enteredFiles) filesJustEntered = true
        // Чей список в RecyclerView — книг или файлов; ряд кнопок «Файлов» — туда же.
        applyListMode()
        refresh()
        binding.filterBar.post { scrollSelectedTabIntoView() }
    }

    /** Переключить вкладку на соседнюю: [step] = +1 вправо, -1 влево.
     *
     *  29.10.2026, просьба Сержа. Возвращает true, если переключили: на краю ряда
     *  свайп ничего не делает (и не мешает прокрутке полки). */
    private fun switchFilter(step: Int, how: String): Boolean {
        if (currentTabModes.size < 2) return false
        val idx = currentTabModes.indexOf(filterMode)
        if (idx < 0) return false
        val next = idx + step
        if (next !in currentTabModes.indices) return false
        Diag.log(
            act, "shelf",
            "вкладки: переключаю $how на «" +
                getString(LibraryActivity.tabLabelRes(currentTabModes[next])) + "»"
        )
        selectFilter(currentTabModes[next])
        return true
    }

    /** Горизонтальный свайп по полке листает вкладки.
     *
     *  29.10.2026, уточнение Сержа: «свайпаю двумя пальцами вправо и влево — так же,
     *  как листаю главы в книге, и так по всей библиотеке». В книге это делает
     *  `MainActivity.installSwipe` на списке строк: скринридер одиночные свайпы
     *  забирает себе, а двухпальцевые отдаёт приложению. Поэтому здесь ТОТ ЖЕ
     *  способ, а не действия доступности (они, как выяснилось, до нас не доходили):
     *  слушатель касания на списке книг, на строке вкладок и на заголовке.
     *
     *  Считаем жест по скорости и смещению, как в читалке: `dx` больше 60 точек,
     *  по горизонтали дальше, чем по вертикали, скорость больше 300 точек в
     *  секунду. Вертикальные двухпальцевые свайпы (прокрутка полки) не трогаем. */
    // Подсказка линта про performClick отключена намеренно: этот слушатель ловит
    // только боковой жест и во всех прочих случаях отдаёт событие наружу
    // возвращаемым false, поэтому касание доходит до штатной обработки строки и
    // кнопок, и нажатие происходит само. Звать performClick вручную — удвоить его.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachFilterSwipes() {
        var velocityTracker: VelocityTracker? = null
        binding.root.doOnAttach { root ->
            root.doOnDetach {
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        var downX = 0f
        var downY = 0f
        var multi = false
        var where = "полка"
        val listener = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    multi = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(e) }
                }
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (e.pointerCount >= 2) multi = true
                    velocityTracker?.addMovement(e)
                }
                MotionEvent.ACTION_UP -> {
                    val tracker = velocityTracker ?: return@OnTouchListener false
                    tracker.addMovement(e)
                    tracker.computeCurrentVelocity(1000)
                    val vx = tracker.xVelocity
                    tracker.recycle()
                    velocityTracker = null
                    val dx = e.x - downX
                    val dy = e.y - downY
                    val horiz = abs(dx) > dp(SWIPE_MIN_DP / 2) && abs(dx) > abs(dy) && abs(vx) > 300
                    // 29.10.2026: жест можно выключить галочкой в настройках
                    // библиотеки — тогда вкладки свайпом не листаются вовсе.
                    val allowed = swipeEnabled() && (multi || !screenReaderOn())
                    if (horiz && allowed) {
                        Diag.log(
                            act, "shelf",
                            "свайп ${if (vx < 0) "влево" else "вправо"} по полке ($where): " +
                                "dx=${dx.toInt()} dy=${dy.toInt()} vx=${vx.toInt()} " +
                                "пальцев ${e.pointerCount}${if (multi) " (двумя)" else ""}"
                        )
                        switchFilter(if (vx < 0) 1 else -1, "свайпом по полке")
                        return@OnTouchListener true
                    }
                    if (abs(dx) > dp(SWIPE_MIN_DP / 2)) {
                        // Почему жест не признан свайпом — в журнал: без этого не
                        // отличить «жест не дошёл» от «дошёл, но не свайп».
                        Diag.log(
                            act, "shelf",
                            "жест по полке не свайп ($where): dx=${dx.toInt()} " +
                                "dy=${dy.toInt()} vx=${vx.toInt()} пальцев ${e.pointerCount}, " +
                                "диктор ${if (screenReaderOn()) "включён" else "выключен"}"
                        )
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
                else -> Unit
            }
            false
        }
        binding.bookList.setOnTouchListener(listener)
        binding.filterScroll.setOnTouchListener(listener)
        binding.tvTitle.setOnTouchListener(listener)
        // 29.10.2026, жалоба Сержа: «в пустых „Прочитанных“ свайп не работает ни
        // туда, ни сюда». Список книг на пустой вкладке больше не прячется (см.
        // activity_library.xml), а касание ловим ещё и на самом сообщении и на
        // корне окна — на случай, если палец лёг мимо списка.
        binding.root.setOnTouchListener(listener)
        binding.tvEmpty.setOnTouchListener(listener)
        // Жест диктора (действия прокрутки) — вторым путём: на строке вкладок и на
        // сообщении пустой вкладки. Он приходит не касанием, свайп-слушатель его не
        // увидит, а на пустой вкладке диктору больше нечего листать.
        bindScrollActions(binding.filterBar)
        bindScrollActions(binding.tvEmpty)
    }

    /** Включён ли свайп по вкладкам (галочка в настройках библиотеки). */
    private fun swipeEnabled(): Boolean =
        prefs.getBoolean(KEY_LIB_SWIPE, LIB_SWIPE_DEFAULT)

    /** Включён ли экранный диктор: одиночные свайпы тогда его, нашими считаем
     *  только двухпальцевые (то же правило, что в читалке). */
    private fun screenReaderOn(): Boolean {
        val am = act.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        val talkback = "com.google.android.marvin.talkback"
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            .any { it.resolveInfo?.serviceInfo?.packageName == talkback }
    }

    /** Навесить на вид обработку действий «прокрутить вперёд/назад». */
    private fun bindScrollActions(v: View) {
        v.accessibilityDelegate = filterSwipeDelegate
    }

    /** Жест диктора «прокрутить влево/вправо» на вкладках: он приходит не
     *  касанием, а действием доступности, поэтому свайп-слушатель его не увидит.
     *  Объявляем строку вкладок «листаемой» и сами обрабатываем эти действия.
     *  Обычные действия (фокус, нажатие) отдаём дальше — `super`. */
    private val filterSwipeDelegate: View.AccessibilityDelegate by lazy {
        object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val idx = currentTabModes.indexOf(filterMode)
                if (idx > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                if (idx in 0 until currentTabModes.size - 1) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                // Диктор шлёт «прокрутить вперёд/назад» — это и есть жест двумя
                // пальцами. Отдельных «влево/влево» в старом API нет, а эти два
                // действия TalksBack и посылает.
                if (swipeEnabled()) when (action) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ->
                        if (switchFilter(1, "жестом диктора")) return true
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD ->
                        if (switchFilter(-1, "жестом диктора")) return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    /** msg1807/1811: на время холодного авто-открытия полка - лишь промежуточный
     *  кадр перед книгой; озвучиться должен только заголовок окна «Библиотека».
     *  Скринридер цеплялся и за вкладки-фильтры («…, вкладка, выбрана», msg1807),
     *  и за наполненный фоновым сканом список книг («названия книги», msg1811).
     *  В [hidden] прячем от a11y-дерева ВЕСЬ контент полки (вкладки, кнопки,
     *  список, подсказку) - у окна не остаётся фокусируемых элементов, а имя окна
     *  объявляет само окно, не контент. В обычном состоянии возвращаем AUTO.
     *  Визуально ничего не меняется. */
    private fun suppressShelfA11y(hidden: Boolean) {
        val mode = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        binding.filterBar.importantForAccessibility = mode
        // Прокручиваемый ряд вкладок без этого сам стал бы целью диктора на
        // холодном открытии («горизонтальная прокрутка») — прячем вместе с ним.
        binding.filterScroll.importantForAccessibility = mode
        binding.btnLast.importantForAccessibility = mode
        binding.btnCatalogs.importantForAccessibility = mode
        binding.btnMore.importantForAccessibility = mode
        // 19.11.2026: ряд кнопок вкладки «Файлы» — часть контента полки, прячем
        // вместе с ним на время холодного авто-открытия.
        binding.filesBar.importantForAccessibility = mode
        binding.bookList.importantForAccessibility = mode
        binding.tvEmpty.importantForAccessibility = mode
    }

    /** Рipple-подложка под клик (attr), как у обычных кнопок/вкладок. */
    private fun selectableItemBackground(): Drawable? {
        val out = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            getDrawable(out.resourceId)
        } else null
    }

    // ---------------- Список ----------------

    /** Чей список стоит в [ActivityLibraryBinding.bookList]: книг или файлов.
     *  Вкладка «Файлы» (19.11.2026) делит с полкой один RecyclerView, поэтому
     *  при переключении меняем адаптер и показываем/прячем ряд её кнопок.
     *  23.11.2026 (Серж: «делай одинаково для всех»): вид «список/сетка»
     *  больше НЕ привязан к полке — раскладку ставит applyViewMode обоим
     *  спискам, сетка есть и на «Файлах» (карточки файлов с обложками). */
    private fun applyListMode() {
        val files = filterMode == FILTER_FILES
        binding.filesBar.visibility = if (files) View.VISIBLE else View.GONE
        if (files) {
            browser.attach()
        } else if (binding.bookList.adapter !== adapter) {
            binding.bookList.adapter = adapter
        }
        applyViewMode()
    }

    private fun refresh() {
        // Вкладка «Файлы» — не реестр: показом папки ведёт [FileBrowser], и
        // дедупликация записей ниже его списка не касается (19.11.2026).
        if (filterMode == FILTER_FILES) {
            // 24.11.2026 (жалоба Сержа: «когда активна вкладка Файлы, кнопка
            // сетевой библиотеки съезжает влево, а кнопка последней книги
            // исчезает»): ранний возврат обходил updateContinueButton — при
            // запуске прямо на «Файлах» btnLast оставался с XML-умолчания
            // (gone), и btnCatalogs — единственный видимый ребёнок ряда —
            // уезжал к левому краю. Кнопка последней книги нужна на всех
            // вкладках: ряд не должен менять форму.
            updateContinueButton()
            browser.refresh(filesJustEntered)
            filesJustEntered = false
            return
        }
        // Страховка: вкладку «Файлы» могли скрыть в Настройках, пока на ней
        // стояли (forgetActiveFilter) — к книжному списку возвращаем адаптер.
        if (binding.bookList.adapter !== adapter) applyListMode()
        // msg2713/2717: у каждой вкладки-фильтра своя сортировка — перечитываем
        // её под актуальный фильтр при каждой пересборке полки.
        sortMode = LibraryActivity.tabSort(prefs, filterMode)
        // 18.12.2026 (жалоба тестера «библиотека грузится дольше», у него много
        // скачанных книг): замер по частям — склейка дублей, сортировка, сборка
        // строк. Без этих чисел жалоба на скорость неразличима: тормозить может и
        // реестр, и группы серий, и обновление списка.
        val rMerge = SystemClock.elapsedRealtime()
        // msg1333/1336: при каждом показе полки склеиваем старые дубли одной
        // скачанной книги (две записи с одним sourceUrl — оригинал и копия
        // «… (1)»). BookStore уже убрал проигравшие записи, здесь чистим их
        // файлы на диске, чтобы авто-скан папки не вернул копию отдельной
        // строкой. Новые дубли не появятся: каталог узнаёт скачанное по sourceUrl.
        //
        // 18.12.2026 (жалоба тестера «полка падает» на 5000 книгах). Три склейки
        // ниже — это полный проход по реестру, а `mergeSameFileCopies` ещё и
        // канонические пути (запрос к файловой системе на каждую запись), и
        // стирание файлов. Звали их на КАЖДЫЙ показ полки: переключение вкладки,
        // возврат из читалки, снятие галочки. На пяти тысячах записей — лишние
        // 0,3-2 с главной нитки на ровном месте, когда реестр не менялся вовсе.
        // Ключ — тот же, что у [shelfDerivedData]: [BookStore] после любой правки
        // отдаёт НОВЫЙ объект списка, поэтому сверка по ссылке надёжна.
        val registry = BookStore.all(act)
        val tReg = SystemClock.elapsedRealtime()
        val merged = shelfMerged
        val all: List<BookRecord> = if (merged != null && shelfMergedFrom === registry) {
            merged
        } else BookStore.batch(act) {
            // Пакетный режим (см. [BookStore.batch]): иначе каждая из склеек ниже
            // перетирает весь `library.json` — на 5000 записях это 4 МБ за раз, а
            // за один показ полки таких записей было две (замер 18.12.2026:
            // 278 мс + 199 мс на главной нитке).
            val (_, dupUris) = BookStore.mergeSourceDuplicates(act)
            val tSrc = SystemClock.elapsedRealtime()
            if (dupUris.isNotEmpty()) {
                // Файлы дублей снимаем по одному (это дело диска), а метку «не
                // возвращать при скане» — ОДНИМ разом, и в журнал — ОДНОЙ строкой.
                val gone = dupUris.filter { deleteDupFile(it) }
                if (gone.isNotEmpty()) hideManyFromScan(gone)
                Diag.log(
                    act, "lib",
                    "склеены дубли скачанных книг: ${dupUris.size}, файлов стёрто ${gone.size}",
                )
            }
            val tDel = SystemClock.elapsedRealtime()
            // msg4348: две записи с ОДНИМ названием — на слух это одна книга, и
            // какую из двух строк он откроет, то место и всплывёт: у каждой свой
            // прогресс. Отсюда жалоба «книга не запоминает место». Файлы на диске не
            // трогаем — убираем лишнюю запись и прячем её адрес от авто-скана.
            val (all1, titleDupUris) = BookStore.mergeSameTitleCopies(act)
            val tTitle = SystemClock.elapsedRealtime()
            if (titleDupUris.isNotEmpty()) {
                // Одна запись меток и ОДНА строка журнала на всю пачку: прежде на
                // каждый склеенный дубль уходили перезапись всего файла настроек и
                // открытие файла журнала — при сотнях таких записей полка висела
                // столько секунд, что система поднимала «App isn't responding».
                hideManyFromScan(titleDupUris)
                val sample = titleDupUris.take(3).joinToString(", ") { uriTail(it) }
                Diag.log(
                    act, "lib",
                    "склеена вторая строка той же книги (файл не тронут): " +
                        "${titleDupUris.size} шт.$sample",
                )
            }
            val tHide = SystemClock.elapsedRealtime()
            // msg1345/1346: sourceUrl-склейка не видит пару «скачано в папку (file://)
            // + авто-скан той же папки (content://)» — у скана sourceUrl нет. Если
            // папку удалось сопоставить с реальным путём, склеиваем и такие: один
            // файл на диске = одна запись, сохраняем с прогрессом чтения.
            val resolver = treeResolver()
            val done = if (resolver != null) mergeSameFileCopies(resolver) else all1
            // Разбивка по стадиям (18.12.2026, жалоба тестера на 5000 книгах): без
            // неё «склейка дублей 1392 мс» — это догадка, а не диагноз. Тут видно,
            // сколько стоит разбор адресов и канонизация путей (`по файлу`), сколько
            // — сравнение названий (`по названию`), сколько — стирание файлов и
            // метки, и сколько — сохранение всего реестра после снятия дублей.
            Diag.log(
                act, "lib",
                "склейка дублей по стадиям: записей ${registry.size} " +
                    "по ссылке ${tSrc - tReg} мс (файлов ${tDel - tSrc} мс), " +
                    "по названию ${tTitle - tDel} мс (метки ${tHide - tTitle} мс), " +
                    "по файлу ${SystemClock.elapsedRealtime() - tHide} мс, " +
                    "папка ${if (resolver != null) "сопоставлена" else "не читается"}}",
            )
            shelfMergedFrom = done
            shelfMerged = done
            done
        }
        val rSort = SystemClock.elapsedRealtime()
        // Фильтр по статусу (msg643): «Все» — без фильтра, конкретный статус —
        // только книги с ним; «Избранное» (msg2555) — по флагу favorite, книги
        // любого статуса. Сортировка применяется уже к отфильтрованному списку.
        val shown = when (filterMode) {
            FILTER_ALL -> all
            FILTER_FAV -> all.filter { it.favorite }
            else -> all.filter { it.status == filterMode }
        }
        // msg2713/2717: сортировка у каждой вкладки своя и гибкая — шесть режимов
        // с умным вторичным порядком внутри (см. sortBooks).
        val sorted = sortBooks(shown, sortMode)
        lastSorted = sorted
        val rSorted = SystemClock.elapsedRealtime()
        // 24.10.2026: в журнал — чем на самом деле отсортирована полка. Серж:
        // «она всё равно стоит второй, хотя я её читаю» — по этой строке видно,
        // какая вкладка открыта, какая у неё сортировка и что легло первым.
        // Без неё приходилось угадывать по экрану.
        // 18.12.2026: сколько серий стало заголовками, пишет следующая строка
        // («полка собрана») — по готовым строкам экрана. Прежний подсчёт
        // `ShelfGroups.countOf` считал группы по-старому («автор + имя», без ленты)
        // и врал: на замере он сказал «серий 480», а на экране их 175 — плюс один
        // полный обход реестра на пустое место.
        Diag.log(
            act, "shelf",
            "полка: вкладка $filterMode, сортировка $sortMode, книг ${sorted.size}; " +
                "первая «${sorted.firstOrNull()?.displayTitle ?: "—"}»; " +
                "склейка дублей ${rSort - rMerge} мс, сортировка ${rSorted - rSort} мс",
        )
        rebuildShelf()
        // Полка построена на этом экземпляре — L1b может не трогать её при
        // возврате из ридера (msg1585: свежий экран без refresh остался бы пустым).
        shelfReady = true
        // Реестр пришлось спасать из повреждённого файла (см. [BookStore.load]):
        // говорим один раз и сразу гасим флаг. Без этой строки человек видит
        // полку короче, чем оставил, и решает, что книги удалились, — ровно та
        // жалоба, по которой потом нечем разбираться (19.12.2026).
        BookStore.takeRecoveryNote(act)?.let { toast(it) }
        // Текущий список — по нему возврат фокуса на открывавшуюся книгу (msg1468).
        shownRecords = sorted
        val empty = sorted.isEmpty()
        binding.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        // 29.10.2026: список книг НЕ прячем даже на пустой вкладке. Скрытый
        // список оставлял середину экрана простым текстом, и жест скринридера
        // забирал себе — свайп по пустым «Прочитанным» не работал. Теперь список
        // всегда на месте (он и держит нижний ряд кнопок внизу), а сообщение
        // «Книг в этой категории пока нет» рисуется поверх него.
        binding.bookList.visibility = View.VISIBLE
        // Библиотека пуста и фильтр пуст — это разные сообщения: в первом случае
        // зовём добавить книгу, во втором подсказываем сменить вкладку-фильтр.
        if (empty) {
            binding.tvEmpty.text = getString(
                if (all.isEmpty()) R.string.books_empty else R.string.lib_filter_empty
            )
        }
        updateContinueButton()
    }

    /** msg1938/msg2108: умная кнопка быстрого входа в последнюю книгу — текст с
     *  её названием, чтобы было слышно, куда ведёт («Открыть книгу: Война и мир»).
     *  msg3202/msg3206: кнопка НЕ исчезает и НЕ становится неактивной. Цель
     *  (BookStore.continueTarget) — последняя книга (KEY_URI), если её файл ещё
     *  жив; удалили её (сдвоенная копия стёрла файл) — самая свежая из остальных
     *  открывавшихся книг с живым файлом; открытых книг не осталось — кнопка
     *  остаётся видимой и АКТИВНОЙ с текстом «Нет открытых книг». Важно не
     *  выключать её (isEnabled=false): TalkBack/Jieshuo при свайп-навигации
     *  пропускают неактивные контролы, и для незрячего кнопка снова «исчезнет» —
     *  ровно жалоба msg3194. Пустой тап даёт тост (openLastBook), а не тишину. */
    private fun updateContinueButton() {
        val target = BookStore.continueTarget(act, prefs.getString(MainActivity.KEY_URI, null))
        continueHasTarget = target != null
        binding.btnLast.visibility = View.VISIBLE
        binding.btnLast.isEnabled = true
        binding.btnLast.text = if (target == null) getString(R.string.continue_last_none)
        else getString(R.string.continue_last_with, target.displayTitle)
    }

    /** Режим «только серии» (галочка в меню «⋮», помнится глобально). */
    private fun onlySeries(): Boolean = prefs.getBoolean(KEY_LIB_ONLY_SERIES, false)

    /** Пересобрать строки полки из уже готового списка книг (16.12.2026).
     *  Зовётся и после `refresh`, и после разворачивания серии: во втором случае
     *  заново склеивать дубли и сканировать папку незачем — книг не изменилось,
     *  изменилось только, какие группы развернуты.
     *  [shownRecords] остаётся списком КНИГ: по нему полка возвращает фокус на
     *  открытую книгу, и путать его с элементами экрана нельзя.
     *  18.12.2026: ключи, имена и номера серии берутся из [shelfDerivedData] —
     *  одного просчёта на показ, а не пяти подряд, как было в 0.9.4. */
    private fun rebuildShelf() {
        val t0 = SystemClock.elapsedRealtime()
        // Диагностика строк — с нового бюджета (см. [ROW_LOG_BUDGET]).
        rowLogLeft = ROW_LOG_BUDGET
        val only = onlySeries()
        val groups = seriesGrouping() || only
        renderedGrouping = groups
        // Один и тот же набор ключей для трёх мест: сборка строк, счёт «всего N» и
        // удаление/докачка всей серии. Разойдутся — полка начнёт показывать одно,
        // а удалять другое (17.12.2026).
        val d = shelfDerivedData()
        val tKeys = SystemClock.elapsedRealtime()
        val expanded = ShelfGroups.expanded(prefs)
        val items = when {
            // «Только серии»: одна строка на каждую серию плюс группа «Без серии»
            // в конце — так ни одна книга не исчезает со списка (16.12.2026).
            only -> ShelfGroups.buildOnlySeries(
                lastSorted,
                expanded,
                getString(R.string.series_none_group),
                d,
            )
            groups -> ShelfGroups.build(lastSorted, expanded, d)
            else -> lastSorted.map { ShelfItem.Book(it, null) }
        }
        val tBuild = SystemClock.elapsedRealtime()
        adapter.submit(items)
        // Тот же список, что отдан адаптеру: индекс совпадает с позицией в списке,
        // и «назад» может по фокусу найти серию (20.12.2026, просьба Сержа).
        shelfRows = items
        // 18.12.2026 (жалоба тестера: «после обновления библиотека грузится
        // дольше», книг у него много): в журнал — сколько стоила каждая часть
        // сборки полки. Без этих чисел жалоба на скорость неразличима: «тормозит»
        // может быть и реестр, и склейка дублей, и группы серий, и DiffUtil.
        // `ключи серий` здесь почти всегда 0 мс: пересчёт берётся из кэша и
        // случается только когда реестр правда изменился.
        Diag.log(
            act, "shelf",
            "полка собрана: записей ${BookStore.all(act).size}, книг на вкладке " +
                "${lastSorted.size}, строк на экране ${items.size}, серий " +
                "${items.count { it is ShelfItem.Header }}; " +
                "ключи серий ${tKeys - t0} мс, сборка строк ${tBuild - tKeys} мс, " +
                "обновление списка ${SystemClock.elapsedRealtime() - tBuild} мс",
        )
    }

    private fun rowText(rec: BookRecord, number: String? = null): String {
        val meta = ArrayList<String>()
        rec.author?.takeIf { it.isNotBlank() }?.let { meta.add(it) }
        // 16.12.2026: серия показывается при ЛЮБОЙ сортировке — раньше строка
        // «Серия: …, книга 2» появлялась только в режиме «по сериям», и в
        // обычном алфавитном списке книги серии выглядели случайным набором.
        // Внутри развернутой группы ([number] задан) серию не повторяем: её уже
        // сказал заголовок, а номер книги стоит в начале строки.
        if (number == null) seriesRowText(rec)?.let { meta.add(it) }
        // Статус — только в «Все»: в отфильтрованном списке он одинаков у каждой
        // строки и только засоряет озвучку. Прогресс оставляем везде. Метку
        // «в избранном» показываем вне вкладки «Избранное» — там она у всех.
        if (filterMode == FILTER_ALL) meta.add(statusLabel(rec.status))
        if (rec.favorite && filterMode != FILTER_FAV) meta.add(getString(R.string.fav_label))
        if (rec.lastOpenedAt > 0L) progressText(rec)?.let { meta.add(it) }
        val head = if (number == null) {
            rec.displayTitle
        } else {
            // Порядок внутри серии слышен сразу: «2. Трон рассветного утра».
            getString(R.string.series_book_prefix, number, rec.displayTitle)
        }
        return if (meta.isEmpty()) head else head + "\n" + meta.joinToString(" · ")
    }

    /** Серия для строки полки: «Серия: Хроники Амбера, книга 2». null — серии нет.
     *  16.12.2026: имя и номер берём из [Series] — то есть не только из FB2, но и
     *  из названия книги, имени файла и папки «Автор/Серия», куда ложится пачка из
     *  каталога. Иначе EPUB и TXT никогда не имели бы подписи серии, и grouping для
     *  них не работал бы. */
    private fun seriesRowText(rec: BookRecord): String? {
        val s = Series.nameOf(rec, booksRootForGroups()) ?: return null
        val no = Series.numberOf(rec)
        return if (no == null) getString(R.string.series_row, s)
        else getString(R.string.series_row_no, s, no)
    }

    /** Процент для цифры в углу обложки (23.09.2026). Отличие от [progressText]
     *  одно: у книги, которую НИ РАЗУ не открывали, цифры нет вовсе — на полке не
     *  нужен ряд «0%», по нему не видно, что читается, а что нет. Начатая книга
     *  с ещё не посчитанным процентом показывается как 0%, дочитанная — как 100.
     *  Значение только для глаз: диктору процент приходит текстом карточки.
     *
     *  24.10.2026: «дочитана» — это ПРОЦЕНТ, а не только статус. Иначе книга,
     *  которую открыли заново с начала, оставалась на полке со 100%, хотя внутри
     *  стоит ноль (жалоба Сержа: «в библиотеке 100% прочитано, а внутри ноль»).
     *  Отметку снимает [ReaderEngine.writePlaceToRecord], когда человек уходит от
     *  конца книги; здесь — страховка для записей, сделанных до этой правки. */
    private fun coverPercent(rec: BookRecord): Int? = when {
        rec.status == BookRecord.STATUS_FINISHED && rec.readPct >= FINISHED_PCT -> 100
        rec.status == BookRecord.STATUS_FINISHED -> rec.readPct.coerceIn(0, 99)
        rec.readPct > 0 -> rec.readPct.coerceIn(0, 100)
        rec.status == BookRecord.STATUS_READING -> 0
        rec.chapter > 0 || rec.sentence > 0 -> 0
        else -> null
    }

    /** «прочитано N%» (msg656): дочитанная книга — 100%, у остальных — процент,
     *  который ридер сохранил в запись при открытии/паузе. У старых записей
     *  (открыты до появления поля процента) число неизвестно — возвращаем null,
     *  строку прогресса не показываем; она появится после первого же открытия
     *  книги, когда ридер пересчитает позицию. */
    private fun progressText(rec: BookRecord): String? {
        val pct: Int? = when {
            // 24.10.2026: 100% — только когда книга и правда стоит в конце
            // (процент 99-100). Книга «дочитана», но открыта заново с начала,
            // теперь показывает своё настоящее место (жалоба Сержа: «в библиотеке
            // 100% прочитано, а внутри книжки ноль»). Отметку «дочитана» снимает
            // [ReaderEngine.writePlaceToRecord] при первом же сохранении места.
            rec.status == BookRecord.STATUS_FINISHED && rec.readPct >= FINISHED_PCT -> 100
            rec.status == BookRecord.STATUS_FINISHED -> rec.readPct.coerceIn(0, 99)
            rec.readPct > 0 -> rec.readPct.coerceIn(0, 100)
            rec.chapter > 0 || rec.sentence > 0 -> null
            else -> 0
        }
        // msg4322 (диагностика): из чего полка взяла цифру для строки книги.
        // Сергей: «ползунком дошёл до 20%, вышел — на полке 0%». Здесь видно,
        // что лежит в записи: место, процент и что из этого показано.
        // msg4348: к строке добавлены имя файла и хвост адреса — по логу видно,
        // один это файл под двумя адресами или две разные книги с одним
        // названием (на слух их не различить, отсюда путаница с местом).
        //
        // 18.12.2026 (жалоба тестера на 5000 книгах «полка падает»): ЭТА СТРОКА
        // писалась на КАЖДУЮ привязанную строку списка, а `Diag.log` — это
        // @Synchronized открытие файла, запуск на каждой прокрученной строке.
        // На полке в пять тысяч книг человек пролистывает её за минуты, журнал
        // разрастается за порог обрезки — и с той поры КАЖДАЯ новая строка ещё и
        // перечитывает + переписывает весь журнал. Замер: 25 свайпов по полке из
        // 5000 книг добавили 21 КБ журнала (около сотни открытий файла) на главной
        // нитке. Теперь строк не больше [ROW_LOG_BUDGET] на одну сборку полки:
        // разбор «почему 0%» остаётся возможным (жалобы приходят на свежей полке),
        // а прокрутка перестает стоить дисковых операций.
        if (rowLogLeft > 0) {
            rowLogLeft--
            Diag.log(
                act, "shelf",
                "строка «${rec.displayTitle}» [${rec.name}, ${uriTail(rec.uri)}]: " +
                    "запись глава ${rec.chapter}, предл. ${rec.sentence}, " +
                    "процент ${rec.readPct} → " + (pct?.let { "$it%" } ?: "без строки прогресса") +
                    // 24.10.2026: статус и время открытия — чтобы разбирать порядок
                    // полки по журналу, а не по экрану («почему моя книга вторая»).
                    "; статус ${rec.status}, открыта ${rec.lastOpenedAt}"
            )
        }
        return pct?.let { getString(R.string.lib_progress_pct, it) }
    }

    private fun statusLabel(status: Int): String = getString(
        when (status) {
            BookRecord.STATUS_FINISHED -> R.string.status_finished
            BookRecord.STATUS_READING -> R.string.status_reading
            else -> R.string.status_new
        }
    )

    private fun dp(v: Int): Int = (act.resources.displayMetrics.density * v).toInt()

    /** Сколько колонок в сетке. При крупном системном шрифте — одна: это слой для
     *  слабовидящих, а в двух колонках крупная подпись не помещается. Им важнее
     *  читаемое название под большой обложкой, чем плотность полки (решение
     *  Сергея 23.09.2026). Множитель спрашиваем у СИСТЕМНОЙ настройки: своя ручка
     *  «размер текста» 30.10.2026 ушла, а размер шрифта книги ([BookFont]) полку не
     *  меняет. */
    private fun gridColumns(): Int =
        if (act.resources.configuration.fontScale > 1.15f) 1 else GRID_COLUMNS

    /** Размер обложки карточки-сетки, под который BookCovers декодирует
     *  картинку и рисует заглушку. Ширина — колонка сетки минус отступы
     *  (поля окна, поля и внутренние поля карточки), высота — та же, что у
     *  ImageView в item_book_grid (170dp): размер карточки обязан быть
     *  одинаковым у всех книг, иначе полка «дышит». */
    private fun coverCardWidthPx(): Int {
        val columns = gridColumns().coerceAtLeast(1)
        val side = dp(12) + columns * dp(16) + columns * dp(24)
        return ((act.resources.displayMetrics.widthPixels - side) / columns).coerceAtLeast(dp(80))
    }

    private fun coverCardHeightPx(): Int = dp(170)

    // ——— msg2713/2717: гибкая сортировка по вкладкам ———
    // У каждой вкладки-фильтра своя запомненная сортировка (tabSortKey). Долгое
    // удержание вкладки открывает диалог для НЕЁ; «⋮ → Сортировка» (showGlobalSortDialog)
    // по-прежнему задаёт ОБЩУЮ для полки — она действует на вкладки без персональной.
    // Режимы с умным вторичным порядком: внутри каждой группы — по названию,
    // чтобы полка читалась предсказуемо.

    private fun titleKey(a: BookRecord) = a.displayTitle.lowercase(Locale.ROOT)

    /** Книга с уже посчитанными ключами сортировки — см. [sortBooks]. */
    private class SortRow(
        val rec: BookRecord,
        val title: String,
        val author: String,
        val series: String,
        val number: Double,
        val grouped: Boolean,
        val size: Long,
    )

    /** Отсортировать отфильтрованный список [list] по режиму [mode].
     *
     *  18.12.2026 (жалоба тестера: «после обновления библиотека грузится дольше»,
     *  записей у него около двух тысяч). Ключи стояли ВНУТРИ селекторов
     *  `compareBy`, а Kotlin звал селектор на КАЖДОЕ сравнение: вместо двух тысяч
     *  раз — под сорок тысяч вызовов на один показ полки. Замер на эмуляторе:
     *  «по названию» 158 мс, «по сериям» — больше секунды, и это только
     *  сортировка. Теперь список один раз раскладывается в [SortRow] с готовыми
     *  ключами, сортируется по полям и собирается обратно. Порядок прежний: те же
     *  ключи и тот же вторичный порядок по названию. Серийные ключи берутся из
     *  [shelfDerivedData] — того же просчёта, по которому полка собирает группы,
     *  чтобы «по сериям» не рассорировал книги иначе, чем они сгруппированы. */
    private fun sortBooks(list: List<BookRecord>, mode: Int): List<BookRecord> {
        val bySeries = mode == SORT_SERIES || mode == SORT_SERIES_TOP
        val d = if (bySeries) shelfDerivedData() else null
        val rows = list.map { rec ->
            val key = if (bySeries) d?.keys?.get(rec) else null
            SortRow(
                rec = rec,
                title = rec.displayTitle.lowercase(Locale.ROOT),
                author = (rec.author ?: "").lowercase(Locale.ROOT),
                series = if (bySeries) (d?.names?.get(rec) ?: "").lowercase(Locale.ROOT) else "",
                number = if (bySeries) Series.orderKey(d?.numbers?.get(rec)) else 0.0,
                // Группа, которую полка действительно показывает заголовком: ключ
                // есть И имя серии нашлось. Иначе книга стоит в блоке без серии.
                grouped = key != null && d?.groupNames?.containsKey(key) == true,
                size = if (mode == SORT_SIZE) fileSizeBytes(rec) else 0L,
            )
        }
        val cmp: Comparator<SortRow> = when (mode) {
            // Сначала новые (по дате добавления), внутри — по названию.
            SORT_DATE -> compareByDescending<SortRow> { it.rec.addedAt }.thenBy { it.title }
            // По автору: без автора — в конец; внутри автора — по названию.
            SORT_AUTHOR -> compareBy<SortRow>({ it.author.isBlank() }, { it.author }, { it.title })
            // Недавно читанные сверху; никогда не читанные — в конец по названию.
            SORT_LASTREAD -> compareByDescending<SortRow> { it.rec.lastOpenedAt }.thenBy { it.title }
            // Больше файл — выше (размер посчитан один раз на книгу, см. кэш).
            SORT_SIZE -> compareByDescending<SortRow> { it.size }.thenBy { it.title }
            // «Сначала недочитанные»: дочитанные уходят вниз, обе группы — по названию.
            SORT_UNFINISHED -> compareBy<SortRow>(
                { it.rec.status == BookRecord.STATUS_FINISHED },
                { it.title },
            )
            // msg6042: «по сериям». Сначала книги с серией — серии подряд, внутри
            // серии по номеру (в fb2 он строкой: «1.5» должен встать между 1 и 2,
            // поэтому сортируем числом), при равных номерах — по названию. Книги
            // без серии (в том числе pdf/docx и те fb2, где её не заполнили) —
            // вниз одним блоком по названию. Так ни одна книга не пропадает.
            SORT_SERIES -> compareBy<SortRow>(
                { it.series.isBlank() },
                { it.series },
                { it.number },
                { it.title },
            )
            // «Серии наверху» (16.12.2026): сначала собранные группы по имени серии
            // и номеру внутри, затем книги вне серий — по названию.
            SORT_SERIES_TOP -> compareBy<SortRow>(
                { !it.grouped },
                { it.series },
                { it.number },
                { it.title },
            )
            else -> compareBy { it.title }
        }
        return rows.sortedWith(cmp).map { it.rec }
    }

    /** Номер книги в серии как число. Пустой или нечисловой — в конец своей
     *  серии (MAX_VALUE): «книга без номера» не должна вставать перед первой.
     *  Запятая как разделитель тоже встречается («1,5»). */
    private fun seriesNumberKey(no: String?): Double =
        no?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: Double.MAX_VALUE

    /** Размер файла книги в байтах. Тяжело для больших полок — считаем один раз
     *  за сессию (кэш) и только когда нужен (режим «по размеру»). */
    private fun fileSizeBytes(rec: BookRecord): Long =
        fileSizeCache.getOrPut(rec.uri) {
            try {
                val u = rec.uri.toUri()
                if (u.scheme == "file") {
                    File(u.path ?: "").takeIf { it.isFile }?.length() ?: 0L
                } else {
                    contentResolver.query(
                        u, arrayOf(OpenableColumns.SIZE), null, null, null
                    )?.use { c ->
                        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
                    } ?: 0L
                }
            } catch (_: Exception) {
                0L
            }
        }

    /** Диалог сортировки для вкладки [mode] (долгое удержание вкладки). Выбор —
     *  персональный для вкладки; пункт «Как у остальных» снимает его и возвращает
     *  вкладку к общей сортировке (KEY_SORT). */
    private fun showSortDialog(mode: Int) {
        // Долгое удержание вкладки «Файлы»: у списка папок своя сортировка —
        // названию нет, автору или серии у файла взяться неоткуда.
        if (mode == FILTER_FILES) {
            browser.showSortDialog()
            return
        }
        val opts = SORT_CHOICES.map { getString(sortLabelRes(it)) }.toMutableList()
        val resetIdx = opts.size
        opts.add(getString(R.string.sort_reset))
        val hasTabSet = prefs.getInt(LibraryActivity.tabSortKey(mode), -1) in SORT_CHOICES
        val checked = if (hasTabSet) {
            SORT_CHOICES.indexOf(LibraryActivity.tabSort(prefs, mode)).coerceAtLeast(0)
        } else {
            resetIdx
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(getString(R.string.tab_sort_dialog, getString(LibraryActivity.tabLabelRes(mode))))
            .setSingleChoiceItems(opts.toTypedArray(), checked) { d, which ->
                prefs.edit {
                    if (which == resetIdx) {
                        remove(LibraryActivity.tabSortKey(mode))
                        if (mode == filterMode) sortMode = LibraryActivity.tabSort(prefs, mode)
                    } else {
                        val s = SORT_CHOICES[which]
                        putInt(LibraryActivity.tabSortKey(mode), s)
                        if (mode == filterMode) sortMode = s
                    }
                }
                d.dismiss()
                announceSortMode(mode)
                if (mode == filterMode) refresh()
            }
            .setNegativeButton(getString(R.string.dialog_close), null)
            .show()
    }

    /** Общая сортировка (меню «⋮ → Сортировка»): применяется ко ВСЕМ вкладкам,
     *  у которых нет персональной (см. showSortDialog — долгое удержание вкладки). */
    private fun showGlobalSortDialog() {
        val opts = SORT_CHOICES.map { getString(sortLabelRes(it)) }.toTypedArray()
        val global = prefs.getInt(KEY_SORT, SORT_TITLE)
        val checked = SORT_CHOICES.indexOf(if (global in SORT_CHOICES) global else SORT_TITLE)
            .coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sort_dialog)
            .setSingleChoiceItems(opts, checked) { d, which ->
                prefs.edit { putInt(KEY_SORT, SORT_CHOICES[which]) }
                sortMode = LibraryActivity.tabSort(prefs, filterMode)
                d.dismiss()
                refresh()
            }
            .setNegativeButton(getString(R.string.dialog_close), null)
            .show()
    }

    /** Озвучить применённую сортировку на метке самой вкладки — слышно, к какой
     *  вкладке относится новый порядок (скринридер, не движок TTS). */
    private fun announceSortMode(mode: Int) {
        val i = currentTabModes.indexOf(mode)
        if (i in filterLabels.indices) {
            filterLabels[i].showStatus(
                getString(R.string.sort_applied, getString(sortLabelRes(LibraryActivity.tabSort(prefs, mode))))
            )
        }
    }

    // ---------------- Меню «Ещё» (⋮) и вид полки (msg646/649) ----------------

    /** Меню «⋮» в шапке вместо четырёх кнопок: открыть файл (бывш. «Добавить»),
     *  сканировать/выбрать папку, сортировка, вид «список/сетка», «Цитаты» (#104).
     *  «О программе» (msg2934) отсюда убран — живёт в Настройках → «Разное»
     *  (msg3061). Если папка ещё не выбрана, пункт про неё предлагает её выбрать. */
    private fun showMoreMenu() {
        // Вкладка «Файлы»: у неё своё меню — обновить, системный выбор файла,
        // доступ ко всему телефону (19.11.2026).
        if (filterMode == FILTER_FILES) {
            browser.showMenu()
            return
        }
        val tree = treeUri()
        val qCount = QuoteStore.all(act).size
        // msg5939/5947: меню одно на всю полку, поэтому пункт «Удалить всё из
        // категории» берёт АКТИВНУЮ вкладку — отдельное меню на каждую вкладку
        // не нужно, подпись и число книг подставляются при каждом открытии.
        // На «Все» пункт теперь есть тоже (Сергей: «добавляй на все, пускай
        // предупреждает просто») — здесь он чистит всю полку, и предупреждение с
        // числом книг тут особенно к месту. Нет пункта только на пустой вкладке:
        // удалять нечего.
        val clearCount = shownRecords.size
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun item(label: String, action: () -> Unit) {
            labels.add(label)
            actions.add(action)
        }

        // msg1676+: «Каталоги», «Настройки» — окнами поверх.
        item(getString(R.string.catalog_title)) {
            startActivity(Intent(act, CatalogWindowActivity::class.java))
        }
        item(getString(R.string.lib_menu_open_file)) {
            // 19.11.2026 (решение Сержа): «открыть файл» теперь ведёт в НАШ
            // менеджер — вкладку «Файлы». Системный выбор остался внутри него
            // (пункт «Выбрать файл системой»), а если человек спрятал вкладку
            // «Файлы» в настройках — идём прежним путём, без самовольства.
            if (LibraryActivity.FILTER_FILES in currentTabModes) {
                selectFilter(LibraryActivity.FILTER_FILES)
            } else {
                act.openDocPicker(arrayOf("*/*")) { uri -> if (uri != null) onBookPicked(uri) }
            }
        }
        item(getString(if (tree == null) R.string.choose_folder else R.string.lib_menu_scan)) {
            onFolderButton()
        }
        item(getString(R.string.lib_menu_sort)) { showGlobalSortDialog() }
        item(getString(R.string.lib_menu_view)) { showViewDialog() }
        // 16.12.2026, просьба Сержа: «при 200 книгах серию надо искать — добавь
        // показ только серий». Одна строка меню, состояние помнится глобально:
        // это способ взгляда, а не порядок, и на всех вкладках он нужен одинаковый.
        item(getString(R.string.lib_menu_only_series)) { showOnlySeriesDialog() }
        item(getString(R.string.quotes_section, qCount)) {
            startActivity(Intent(act, QuotesActivity::class.java))
        }
        if (clearCount > 0) {
            val label = getString(LibraryActivity.tabLabelRes(filterMode))
            // На «Избранном» удалять нечего — там метка: пункт снимает её, книги
            // остаются на полке и файлы целы.
            //
            // 16.10.2026 (264x, просьба Сержа): на вкладке «Все» строки без
            // названия вкладки. Прежде было «Удалить всё из „Все“ (49)» — слова
            // повторяются, и на слух непонятно, что именно удаляют. Здесь ясно
            // сказано: «Удалить все книги (49)».
            item(
                when (filterMode) {
                    FILTER_FAV -> getString(R.string.cat_unfav, label, clearCount)
                    FILTER_ALL -> getString(R.string.cat_clear_all, clearCount)
                    else -> getString(R.string.cat_clear, label, clearCount)
                }
            ) { confirmClearCategory() }
        }
        // 12.10.2026: пункта «Убрать записи без файлов» больше нет (просьба
        // Сержа: «чтобы не было пустых пунктов меню»). Пустая запись теперь
        // отвечает сама — по нажатию на неё (см. openReader → askRemoveDead).
        // msg4693: «Настройки» — прямо перед «Выходом» (одно место во всех
        // меню): в конце списка её и ищут, а не в шапке. msg5939: «Удаление из
        // категории» — строкой выше: место редких разрушающих действий внизу,
        // рядом с «Выходом».
        item(getString(R.string.settings_title)) {
            startActivity(Intent(act, SettingsWindowActivity::class.java))
        }
        item(getString(R.string.app_exit)) { exitApp() }  // msg1278: последним.

        MaterialAlertDialogBuilder(act)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()  // msg1687: без «Закрыть» — меню гасит системный «назад».
    }

    /** msg5939/5947: подтверждение очистки категории. Галочка «удалить и файлы»
     *  — пунктом списка с флажком (setMultiChoiceItems), а не голым квадратиком
     *  в вёрстке: скринридер проговаривает «отмечено/не отмечено», и сам выбор
     *  слышен.
     *  11.12.2026, просьба Сержа: состояние галочки ТЕПЕРЬ ЗАПОМИНАЕТСЯ (раньше
     *  каждый раз было снято, чтобы случайно не снести файлы). Человек сам
     *  решает, как ему удобнее: поставил один раз «удалять и файлы» — так и
     *  будет в следующий раз, и текст подсказки говорит об этом честно. */
    private fun confirmClearCategory() {
        val recs = shownRecords.toList()
        if (recs.isEmpty()) return
        val label = getString(LibraryActivity.tabLabelRes(filterMode))
        if (filterMode == FILTER_FAV) {
            MaterialAlertDialogBuilder(act)
                .setTitle(plurals(R.plurals.cat_unfav_title, recs.size))
                .setMessage(R.string.cat_unfav_msg)
                .setPositiveButton(R.string.cat_unfav_yes) { _, _ -> unfavoriteAll(recs) }
                .setNegativeButton(getString(R.string.dialog_cancel), null)
                .show()
            return
        }
        val title = if (filterMode == FILTER_ALL) {
            plurals(R.plurals.cat_clear_all_title, recs.size)
        } else {
            plurals(R.plurals.cat_clear_title, recs.size, label)
        }
        // 11.12.2026: галочка — НАСТОЯЩИЙ флажок в теле окна, а не
        // setMultiChoiceItems. Проверено на эмуляторе: Material-диалог с
        // сообщением и списком флажков показывает только сообщение, а строка с
        // галочкой в разметку не попадает вовсе — Серж поэтому и просил
        // «добавить галочку», хотя код её передавал.
        val box = CheckBox(act).apply {
            text = getString(R.string.cat_clear_files)
            isChecked = prefs.getBoolean(KEY_CLEAR_WITH_FILES, false)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            textSize = 17f
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(title)
            .setMessage(R.string.cat_clear_msg)
            .setView(box)
            .setPositiveButton(R.string.cat_clear_yes) { _, _ ->
                // Запоминаем выбор человека сразу: это привычка, а не свойство
                // одного окна (просьба Сержа 11.12.2026).
                prefs.edit { putBoolean(KEY_CLEAR_WITH_FILES, box.isChecked) }
                clearCategory(recs, box.isChecked)
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    /** Очистка открытой вкладки (msg5947): убираем ровно то, что видно на полке
     *  — список берём тот же, что отдан адаптеру ([shownRecords]). Файлы трогаем
     *  только по галочке; без неё книгу всё равно прячем от скана, иначе
     *  автоскан вернёт её на полку следующей же строкой. */
    private fun clearCategory(recs: List<BookRecord>, withFiles: Boolean) {
        // Пачкой (см. [shelfBatch]): вкладка «Все» на большой полке — это тысячи
        // книг, и поштучный путь вешал главную нитку надолго.
        val outcomes = shelfBatch { recs.map { removeBook(it, withFiles) } }
        // Файл стереть не удалось — книгу не убираем (см. [BookDelete.book]);
        // таких считаем отдельно, иначе «удалено вместе с файлами» было бы неправдой.
        val kept = outcomes.count { !it.removed }
        val removed = recs.size - kept
        val label = getString(LibraryActivity.tabLabelRes(filterMode))
        Diag.log(
            act, "lib",
            "очищена категория $label: убрано $removed книг, " +
                "файлы ${if (withFiles) "стёрты" else "оставлены"}; " +
                "осталось $kept (файл стереть не удалось)"
        )
        val base = if (filterMode == FILTER_ALL) {
            // 16.10.2026 (264x): «Удалено 49 книг с полки», без «из категории „Все“».
            plurals(
                if (withFiles) R.plurals.cat_cleared_files_all else R.plurals.cat_cleared_all,
                removed
            )
        } else {
            plurals(
                if (withFiles) R.plurals.cat_cleared_files else R.plurals.cat_cleared,
                removed, label
            )
        }
        afterCategoryCleared(
            when {
                kept == 0 -> base
                removed == 0 -> plurals(R.plurals.cat_cleared_file_stays, kept)
                else -> base + " " + plurals(R.plurals.cat_cleared_file_stays, kept)
            }
        )
    }

    /** «Избранное»: снять метку у всех книг вкладки. Книги и файлы на месте. */
    private fun unfavoriteAll(recs: List<BookRecord>) {
        // Пачкой (19.12.2026, замер на 408 книгах): без [shelfBatch] каждая
        // запись тянула свою пересборку и свою запись реестра — ~0,7 с главной
        // нитки и три сохранения вместо одного.
        shelfBatch { recs.forEach { BookStore.upsert(act, it.copy(favorite = false)) } }
        Diag.log(act, "lib", "снята метка «Избранное»: ${recs.size} книг")
        afterCategoryCleared(plurals(R.plurals.cat_unfav_done, recs.size))
    }

    /** Итог очистки категории [msg]: тост (как у одиночного удаления) плюс
     *  announce на шапке — тост скринридеры озвучивают не всегда, а после
     *  удаления пачки молчание читается как «не сработало». Вкладка опустела —
     *  договариваем это и уводим фокус на строку-подсказку: в пустом списке
     *  фокусировать больше нечего. */
    private fun afterCategoryCleared(msg: String) {
        val label = getString(LibraryActivity.tabLabelRes(filterMode))
        refresh()
        toast(msg)
        Vibra.confirm(act)
        val empty = shownRecords.isEmpty()
        // 16.10.2026 (264x): на «Все» пустая полка звучит «На полке больше нет
        // книг», а не «В категории „Все“ больше нет книг».
        val emptyWord = if (filterMode == FILTER_ALL) {
            getString(R.string.cat_cleared_empty_all)
        } else {
            getString(R.string.cat_cleared_empty, label)
        }
        val spoken = if (empty) msg + " " + emptyWord else msg
        binding.tvTitle.showStatus(spoken)
        if (empty) TabNav.a11yFocus(binding.tvEmpty) else TabNav.focusHeader(binding.tvTitle)
    }

    /** msg1278: «Выход из приложения» из библиотеки. Общий для вкладок выход —
     *  TabNav.exitApp: гасит службу чтения и закрывает всю задачу (читалка
     *  до-finish'ается своим onDestroy, где сервис и player гаснут штатно). */
    private fun exitApp() = TabNav.exitApp(act)

    /** Выбор вида полки: список (полные строки) или сетка (текстовые карточки). */
    private fun showViewDialog() {
        val opts = arrayOf(
            getString(R.string.lib_view_list),
            getString(R.string.lib_view_grid),
        )
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.lib_view_title)
            .setSingleChoiceItems(opts, viewMode) { d, which ->
                viewMode = which
                prefs.edit { putInt(KEY_LIB_VIEW, viewMode) }
                d.dismiss()
                applyViewMode()
                refresh()
                toast(getString(R.string.lib_view_changed, getString(
                    if (viewMode == BookAdapter.VIEW_GRID) R.string.lib_view_grid
                    else R.string.lib_view_list
                )))
            }
            .setNegativeButton(getString(R.string.dialog_close), null)
            .show()
    }

    /** Режим списка: показывать все книги или только серии (16.12.2026, просьба
     *  Сержа). На полке из двухсот книг серии разбросаны по алфавиту, и искать их
     *  вслепую долго. Режим «только серии» оставляет одну строку на серию — даже
     *  если в ней одна книга, — и добавляет последнюю группу «Без серии», чтобы ни
     *  одна книга не исчезла со списка. Помнится глобально: это способ взгляда, а
     *  не порядок, и он нужен на любой вкладке. */
    private fun showOnlySeriesDialog() {
        val opts = arrayOf(
            getString(R.string.series_view_all),
            getString(R.string.series_view_only),
        )
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.lib_only_series_title)
            .setSingleChoiceItems(opts, if (onlySeries()) 1 else 0) { d, which ->
                val on = which == 1
                d.dismiss()
                if (on == onlySeries()) return@setSingleChoiceItems
                prefs.edit { putBoolean(KEY_LIB_ONLY_SERIES, on) }
                rebuildShelf()
                toast(getString(
                    if (on) R.string.series_view_on else R.string.series_view_off
                ))
                Diag.log(
                    act, "shelf",
                    "вид списка: ${if (on) "только серии" else "все книги"}, книг на вкладке ${shownRecords.size}",
                )
            }
            .setNegativeButton(getString(R.string.dialog_close), null)
            .show()
    }

    /** Применить вид к полке: сетка — колонки карточек (одна при крупном
     *  шрифте, см. [gridColumns]), список — строки. Зовётся при первом показе и
     *  при смене в меню «Ещё». Вместе с видом ставим галочку обложек: она имеет
     *  смысл только в сетке, и держать её в двух местах незачем.
     *  23.11.2026 (Серж: «делай одинаково для всех»): вид теперь общий и для
     *  вкладки «Файлы» — раскладку ставим одному общему RecyclerView, а
     *  адаптерам говорим «сменить вид» пересозданием холдеров. Новый
     *  layoutManager создаём ТОЛЬКО когда вид или число колонок вправду
     *  сменились: раньше это молча сбрасывало прокрутку при каждом заходе
     *  на вкладку. */
    private fun applyViewMode() {
        adapter.viewMode = viewMode
        adapter.coversEnabled = coversEnabled()
        browser.onViewModeChanged()
        val want = viewMode == BookAdapter.VIEW_GRID
        val lm = binding.bookList.layoutManager
        val have = lm is GridLayoutManager
        val colsOk = !want || (lm as? GridLayoutManager)?.spanCount == gridColumns()
        if (lm == null || have != want || !colsOk) {
            binding.bookList.layoutManager = if (want) {
                GridLayoutManager(act, gridColumns()).apply {
                    // 16.12.2026: заголовок серии занимает ВЕСЬ ряд сетки, а не
                    // одну ячейку — иначе он выглядит как соседняя книга.
                    spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                        override fun getSpanSize(position: Int): Int =
                            adapter.spanAt(position, spanCount)
                    }
                }
            } else {
                LinearLayoutManager(act)
            }
        }
    }

    /** Текущий вид полки для чужих адаптеров (вкладка «Файлы»). */
    fun shelfViewGrid(): Boolean = viewMode == BookAdapter.VIEW_GRID

    /** Обложки для карточек вкладки «Файлы»: тот же источник и те же размеры,
     *  что у полки; null — галочка обложек снята (карточки будут текстовые).
     *  Тип — интерфейс [CoverSource]: сам BookCovers помечен internal. */
    fun fileCardCovers(): CoverSource? = if (coversEnabled()) covers else null

    /** Диалог «Вид: список/сетка» для меню вкладки «Файлы» (23.11.2026) —
     *  один и тот же выбор на все вкладки, просит Сержа не плодить места. */
    fun showShelfViewDialog() = showViewDialog()

    private fun coversEnabled(): Boolean =
        prefs.getBoolean(KEY_LIB_COVERS, LIB_COVERS_DEFAULT)

    /** Озвучка карточки-сетки: то, что видно на карточке (название, автор), и
     *  прогресс чтения — чтобы в сетке тоже было слышно, сколько прочитано
     *  (msg656). Статус, как и раньше, остаётся в полном списке. */
    private fun cardText(rec: BookRecord, number: String? = null): String {
        val author = rec.author?.takeIf { it.isNotBlank() }
        // Внутри развернутой серии название подписывается номером: в сетке на
        // обложке его нарисовать негде (картинка чужая), а порядок слышать надо.
        val head = if (number == null) {
            rec.displayTitle
        } else {
            getString(R.string.series_book_prefix, number, rec.displayTitle)
        }
        val base = StringBuilder(if (author == null) head else head + "\n" + author)
        if (number == null) seriesRowText(rec)?.let { base.append('\n').append(it) }
        if (rec.lastOpenedAt > 0L) progressText(rec)?.let { base.append('\n').append(it) }
        if (rec.favorite && filterMode != FILTER_FAV) base.append('\n').append(getString(R.string.fav_label))
        return base.toString()
    }

    // ---------------- Автобэкап (#100) ----------------

    /** Автобэкап по расписанию: дешёвый гейт на главном (папка выбрана, частота
     *  включена, срок подошёл), сборка и запись — в фоне, чтобы не задерживать
     *  открытие. Озвучиваем результат, только когда копия реально создалась. */
    private fun maybeAutoBackup() {
        val mode = prefs.getString(BackupStore.KEY_AUTO, BackupStore.AUTO_DEFAULT)
            ?: BackupStore.AUTO_DEFAULT
        if (mode == BackupStore.AUTO_OFF) return
        val period = BackupStore.autoPeriodMs(mode) ?: return
        val last = BackupStore.lastBackupAt(act)
        if (last > 0L && System.currentTimeMillis() - last < period) return
        if (BackupStore.dirUri(act) == null) return
        Thread {
            try {
                val bytes = BackupStore.build(act, includeSettings = true, includeBooks = true)
                val ok = BackupStore.writeAutoFile(act, bytes) != null
                if (ok) BackupStore.recordBackupTime(act)
                runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    if (ok) toast(getString(R.string.backup_created)) else tellBackupFailed()
                }
            } catch (t: Throwable) {
                // Фоновая гигиена (0.3.43, msg1075): автобэкап НЕ должен ронять
                // приложение. Любой сбой пишем в diag.log и спокойно выходим.
                Diag.log(act, "backup", "автобэкап не удался: ${t}")
            }
        }.start()
    }

    // ---------------- Папка с книгами ----------------

    // treeUri() — над классом, одна функция на полку и менеджер (19.11.2026).

    /** Сказать вслух, что автобэкап не записывается (07.11.2026, просьба Сержа:
     *  «пускай приложение спрашивает, а не молчит, что не может»). Папка копий
     *  могла остаться «только для чтения» — прежние сборки сохраняли разрешение
     *  без права записи, — или пропасть совсем; тогда копии молча не писались
     *  вовсе, а человек был уверен, что они есть. Говорим не чаще раза в сутки:
     *  автобэкап пробуется на каждом запуске, и без порога это был бы нудёж. */
    private fun tellBackupFailed() {
        val now = System.currentTimeMillis()
        val toldAt = prefs.getLong(KEY_BACKUP_FAIL_TOLD, 0L)
        val fresh = now - toldAt >= BACKUP_FAIL_TOLD_MS
        Diag.log(
            act, "backup",
            "автобэкап не записался: папка копий не даёт запись (говорю вслух: $fresh)",
        )
        if (!fresh) return
        prefs.edit { putLong(KEY_BACKUP_FAIL_TOLD, now) }
        val msg = getString(R.string.backup_dir_unwritable)
        toast(msg)
        binding.tvTitle.showStatus(msg)
    }

    /**
     * Пункт меню «Сканировать».
     *
     * 16.10.2026 (сборка 264x, просьба Сержа): ПАПКА ВЫБИРАЕТСЯ В НАСТРОЙКАХ,
     * поэтому окна здесь больше нет — нажатие сразу запускает скан. Прежде
     * открывался список «Сканировать сейчас / Другая папка», и чтобы просто
     * просканировать, человеку приходилось выбирать пункт внутри пункта — Серж:
     * «надо как-то это переделать… просто сканировать и ничего не открывать».
     *
     * Папки ещё нет — тогда выбирать нечего, открываем выбор папки (и скан
     * запустится сам после выбора, как и раньше).
     */
    private fun onFolderButton() {
        if (treeUri() == null) {
            act.openTreePicker { uri -> if (uri != null) onFolderPicked(uri) }
            return
        }
        rescanFolder()
    }

    private fun onFolderPicked(tree: Uri) {
        // 07.11.2026 (жалоба тестера: «нажимаю Удалить — книга остаётся в списке»):
        // разрешение на папку сохранялось ТОЛЬКО НА ЧТЕНИЕ. Пока приложение живо,
        // удаление и запись шли — система даёт доступ до конца процесса. После
        // перезапуска SAF отвечал отказом: файл не стирался, запись с полки
        // снималась, и авто-скан возвращал книгу следующей же строкой. Отсюда
        // «удаление не происходит». Просим и чтение, и запись — при выборе папки
        // система даёт оба права по умолчанию. Не дала — откатываемся на чтение,
        // чтобы папка не потерялась вовсе.
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val both = runCatching {
            contentResolver.takePersistableUriPermission(tree, read or write)
        }.isSuccess
        if (!both) {
            // Не дала запись — берём хотя бы чтение, чтобы папка не потерялась.
            runCatching { contentResolver.takePersistableUriPermission(tree, read) }
        }
        Diag.log(
            act, "lib",
            "папка книг: доступ сохранён — " +
                if (both) "чтение и запись" else "ТОЛЬКО ЧТЕНИЕ (удалять и писать не сможем)",
        )
        prefs.edit { putString(KEY_TREE, tree.toString()) }
        folderAskShown = false
        toast(getString(R.string.folder_added))
        rescanFolder()
    }

    private fun rescanFolder() {
        toast(getString(R.string.scanning_start))
        scanInBackground { r ->
            refresh()
            val msg = scanResultText(r)
            toast(msg)
            // Про пропущенное по метке говорим и вслух: «скан ничего не добавил»
            // иначе неотличимо от «в папке пусто» (12.10.2026).
            if (r.skippedHidden > 0) binding.tvTitle.showStatus(msg)
        }
    }

    /** Итог скана словами: если скан что-то пропустил по метке «не возвращать при
     *  скане», говорим и это — «добавлено 0» иначе неотличимо от «в папке пусто».
     *  С 16.10.2026 (264x) добавляем, сколько названий исправили по титульному
     *  листу: иначе «Добавлено новых книг: 0» после скана выглядит как «ничего не
     *  произошло», хотя книги на полке переименовались. */
    private fun scanResultText(r: ScanReport): String {
        val base = if (r.skippedHidden > 0) {
            getString(R.string.folder_scan_result_hidden, r.added, r.skippedHidden)
        } else {
            getString(R.string.folder_scan_result, r.added)
        }
        return if (r.titlesFixed > 0) {
            base + " " + getString(R.string.folder_scan_titles_fixed, r.titlesFixed)
        } else {
            base
        }
    }

    /** Что дал скан папки: сколько книг прибавилось, сколько документов он
     *  пропустил по метке «не возвращать при скане» — она остаётся у книг,
     *  которые убирали БЕЗ удаления файла (см. [BookDelete.book]) — и сколько
     *  названий исправил по титульному листу ([repairShelfTitles]). */
    private data class ScanReport(val added: Int, val skippedHidden: Int, val titlesFixed: Int = 0)

    /** Сколько книг за один скан пробуем переименовать. Открыть PDF и прочитать
     *  первые страницы стоит от 0,2 до 4,6 с (замер 16.10.2026: лёгкая книга
     *  0,24 с, тяжёлый учебник на 38 МБ — 4,6 с), поэтому скан в сотню PDF не
     *  должен тянуться десятки секунд; остальные доделаются следующими сканами. */
    private val TITLE_REPAIR_MAX = 20

    /**
     * ПЕРЕИМЕНОВАТЬ КНИГИ, КОТОРЫЕ СТОЯТ ПОД ИМЕНЕМ ФАЙЛА (16.10.2026, 264x).
     *
     * Берём только PDF (у остальных форматов название есть в метаданных книги),
     * только там, где на полке стоит имя файла или пусто, и никогда не трогаем
     * своё «название для полки» ([BookRecord.customTitle]). Название читаем с
     * титульного листа ([PdfParser.peekPageTitle]) — это те же крупные строки
     * первых страниц, по которым книга называется при открытии.
     *
     * Возврат — сколько названий поправили. Ходит по чужим файлам, поэтому
     * зовётся ТОЛЬКО из фонового потока скана.
     */
    private fun repairShelfTitles(): Int {
        var fixed = 0
        // Пачка: до 20 названий = 20 полных перезаписей реестра (на 5000 записей
        // это ~100 МБ за один скан). 18.12.2026, см. [fixRecordNames].
        BookStore.batch(act) {
            for (rec in BookStore.all(act)) {
                if (fixed >= TITLE_REPAIR_MAX) break
                if (!rec.customTitle.isNullOrBlank()) continue
                val cur = rec.title?.trim().orEmpty()
                if (cur.isNotEmpty() && !cur.equals(rec.name.trim(), ignoreCase = true)) continue
                val ext = rec.uri.substringAfterLast('.', "")
                if (!ext.equals("pdf", ignoreCase = true)) continue
                val file = pdfFileFor(rec.uri) ?: continue
                val t = try {
                    PdfParser.peekPageTitle(file, act.cacheDir)
                } catch (_: Throwable) {
                    null
                } finally {
                    if (file.absolutePath.startsWith(act.cacheDir.absolutePath)) file.delete()
                }
                if (t.isNullOrBlank() || t == cur) continue
                runCatching { BookStore.upsert(act, rec.copy(title = t)) }
                Diag.log(act, "shelf", "название из титульного листа: «$t» (было «$cur»)")
                fixed++
            }
        }
        return fixed
    }

    /** Файл книги для чтения без полного разбора: обычный путь — как есть,
     *  а содержимое SAF-папки копируем во временный файл кэша (провайдер не даёт
     *  pdfbox адрес на диске). Временный файл удаляет вызывающий. */
    private fun pdfFileFor(uri: String): File? {
        val u = uri.toUri()
        if (u.scheme == "file") return File(u.path ?: return null).takeIf { it.isFile }
        val tmp = File(act.cacheDir, "title-${System.nanoTime()}.pdf")
        return try {
            contentResolver.openInputStream(u)?.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
            } ?: return null
            tmp.takeIf { it.length() > 0 }
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    /** Скан в фоне — не вешаем UI, названия из файлов читаем отдельно. */
    private fun scanInBackground(done: (ScanReport) -> Unit) {
        // «Доступ ко всем файлам» и слова о спрятанных книгах — это тост и
        // объявление, то есть вьюхи: спрашиваем на главном потоке, а по чужим
        // файлам ходим уже в фоне.
        val canCheck = !cannotCheckFiles()
        Thread {
            // msg6161: скан — фоновая работа по чужим файлам, и НИ ОДНО исключение
            // отсюда не должно уходить в сторож падений (BookVoiceApp): тот
            // записывает лог и убивает процесс целиком. Симптом был такой:
            // приложение падает, система поднимает его заново, полка снова
            // сканирует тот же файл и снова падает — «падает и запускается по
            // кругу». Один битый или нестандартный файл не имеет права ронять
            // приложение; конкретную причину ловим в разборе метаданных.
            //
            // 30.09.2026 (разбор полки): мёртвые записи считаем ДО скана — скан
            // ищет те же файлы заново и переписывает их адреса, сохраняя место
            // чтения (см. scanFolderWithMeta). Проверка чужого файла — запрос к
            // провайдеру, дело небыстрое; зато она же решает, что убирать, так
            // что делаем её здесь один раз и отдаём скану.
            val deadTwins = if (canCheck) {
                try {
                    ArrayList(deadRecords())
                } catch (_: Throwable) {
                    ArrayList()
                }
            } else {
                ArrayList()
            }
            val report0 = try {
                scanFolderWithMeta(deadTwins)
            } catch (_: Throwable) {
                ScanReport(0, 0)
            }
            // ДОПОЛНИТЕЛЬНЫЕ ПАПКИ ДЛЯ СКАНИРОВАНИЯ (20.11.2026, просьба Сержа):
            // человек добавил в настройках вторую-третью папку — скан обязан
            // проходить по ним ВМЕСТЕ с главной, а не вместо неё. Считаем
            // отдельно и складываем в один итог: и по журналу видно каждую
            // папку, и тост один.
            val extras = try {
                scanExtraFolders()
            } catch (_: Throwable) {
                ScanReport(0, 0)
            }
            val report1 = report0.copy(
                added = report0.added + extras.added,
                skippedHidden = report0.skippedHidden + extras.skippedHidden,
            )
            // НАЗВАНИЯ, ВЗЯТЫЕ ИЗ ТИТУЛЬНОГО ЛИСТА (16.10.2026, 264x, просьба
            // Сержа: «когда мы будем запускать сканирование, наши неправильные
            // названия в библиотеке переделываются?»). Скан смотрит только
            // метаданные файла, а у таких PDF названия там нет вовсе — поэтому
            // дочитываем первые страницы и переписываем запись. В фоне, после
            // скана: список книг обновится уже с новыми названиями.
            val fixedTitles = try {
                repairShelfTitles()
            } catch (_: Throwable) {
                0
            }
            val report = report1.copy(titlesFixed = fixedTitles)
            // Записи, за которыми нет файла, убираем с полки сразу и без вопросов
            // (28.09.2026, просьба Сержа) — до пересборки списка, чтобы книга не
            // мелькнула на полке ещё раз.
            val dead = if (canCheck) {
                try {
                    dropDeadRecords()
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            runOnUiThread {
                if (!act.isFinishing && !act.isDestroyed) {
                    done(report)
                    if (dead.isNotEmpty()) announceDeadRecords(dead)
                }
            }
        }.start()
    }

    /** Записи, за которыми файла нет. Про доступ спрашивает вызывающий: он один
     *  знает, на каком потоке можно говорить и трогать вьюхи. */
    private fun deadRecords(): List<BookRecord> =
        BookStore.all(act).filter { BookStore.fileGone(act, it.uri) }

    /** Файлы чужих папок для нас невидимы без «Доступа ко всем файлам», и
     *  проверка «файла нет» в этом случае врёт (журнал Сержа: «записей без
     *  файлов 27 из 47», хотя файлы на месте). Возвращает true, если судить о
     *  пропаже файлов нельзя; один раз за запуск говорит вслух, что часть книг
     *  спрятана, — иначе полка просто выглядит короче и это похоже на пропажу
     *  (30.09.2026). */
    private fun cannotCheckFiles(): Boolean {
        if (AllFiles.granted(act)) return false
        val external = BookStore.externalCount(act)
        Diag.log(
            act, "shelf",
            "нет доступа ко всем файлам — записи без файлов не проверяю (внешних книг на полке $external)"
        )
        if (external > 0 && !accessMissingTold) {
            accessMissingTold = true
            val msg = plurals(R.plurals.all_files_hidden_books, external)
            toast(msg)
            binding.tvTitle.showStatus(msg)
            // 24.10.2026, просьба Сержа («мне нужно, чтобы приложение само зашло,
            // куда нужно, а я просто нажал „разрешить“»): не только говорим, но и
            // открываем системный экран доступа. Пауза — чтобы объявление успело
            // начаться: экран настроек забирает звук, и слова обрезались бы.
            // Один раз за запуск (признак accessMissingTold выше), иначе человек,
            // вернувшийся без доступа, попадал бы туда снова и снова.
            binding.tvTitle.postDelayed({
                if (!act.isFinishing && !act.isDestroyed) AllFiles.openSettings(act)
            }, 1200)
        }
        return true
    }

    /**
     * Убрать с полки записи, за которыми нет файла. Работает в фоне вместе со
     * сканом папки: ни вопроса, ни кнопки — как просил Серж 28.09.2026 («если
     * файла нет, то и запись пускай уходит без всяких подтверждений»).
     *
     * Защита от системной беды: если мёртвой оказалась половина полки и больше
     * (при полке от шести книг), не трогаем ничего — похоже, недоступен проводник
     * или хранилище, а не книги пропали.
     *
     * Возвращает убранные записи: о них надо сказать словами — книга с полки
     * исчезла не сама, и молчание тут выглядит поломкой.
     */
    private fun dropDeadRecords(): List<BookRecord> {
        // Про «Доступ ко всем файлам» спрашивает вызывающий (scanInBackground):
        // там это можно сказать вслух, а мы здесь в фоне.
        val all = BookStore.all(act)
        if (all.isEmpty()) return emptyList()
        val gone = all.filter { BookStore.fileGone(act, it.uri) }
        if (gone.isEmpty()) return emptyList()
        if (all.size >= 6 && gone.size * 2 >= all.size) {
            Diag.log(
                act, "shelf",
                "записей без файлов ${gone.size} из ${all.size} — не трогаю: похоже на недоступное хранилище"
            )
            return emptyList()
        }
        // Снимаем ОДНИМ сохранением полки (18.12.2026, жалоба тестера на 5000
        // книгах): прежний цикл звал `BookStore.remove` на каждую мёртвую запись,
        // и каждое снимание перетирало весь `library.json`. Когда мёртвых много,
        // фоновый скан не заканчивался никогда, а показ полки ждал реестр под
        // тем же монитором.
        BookStore.removeAll(act, gone.map { it.uri })
        Diag.log(
            act, "shelf",
            "запись без файла убрана с полки: ${gone.size} шт " +
                "(" + gone.take(3).joinToString(", ") { it.name } +
                (if (gone.size > 3) "…" else "") + ")"
        )
        return gone
    }

    /** Сказать словами об убранных записях: не больше трёх имён, дальше числом.
     *  Тост скринридеры озвучивают не всегда, поэтому объявляем и на шапке. */
    private fun announceDeadRecords(gone: List<BookRecord>) {
        val names = gone.take(3).joinToString(", ") { it.name }
        val tail = if (gone.size > 3) " и ещё ${gone.size - 3}" else ""
        val msg = plurals(R.plurals.shelf_dead_removed, gone.size, names + tail)
        toast(msg)
        binding.tvTitle.showStatus(msg)
    }

    /**
     * ПУСТАЯ ЗАПИСЬ (файла нет): сказать вслух и спросить, убрать ли её
     * (12.10.2026, просьба Сержа: «тыкаем на неё — „файла нет“, и система
     * спрашивает, удалить запись или нет»; пункт меню для этого не нужен).
     *
     * Одиночную запись убираем тем же [removeDead], что и раньше убирала пачка:
     * он снимает запись с полки, чистит кэш и говорит об этом словами. Файлы на
     * диске не трогаем — их и так нет.
     */
    private fun askRemoveDead(rec: BookRecord) {
        val gone = getString(R.string.shelf_dead_row, rec.displayTitle)
        toast(gone)
        binding.tvTitle.showStatus(gone)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.shelf_dead_one_title)
            .setMessage(getString(R.string.shelf_dead_one_msg, rec.displayTitle))
            .setPositiveButton(R.string.shelf_dead_one_yes) { _, _ -> removeDead(listOf(rec)) }
            .setNegativeButton(R.string.shelf_dead_one_no, null)
            .show()
    }

    /** Убрать запись, за которой нет файла (зовёт [askRemoveDead] после согласия
     *  человека). Файлы на диске не трогаем: книга вернётся на полку сканом
     *  папки, а место чтения — нет. */
    private fun removeDead(dead: List<BookRecord>) {
        // Одно сохранение полки на всю пачку — см. [dropDeadRecords].
        if (dead.isEmpty()) return
        BookStore.removeAll(act, dead.map { it.uri })
        for (r in dead) {
            // Кэш разобранного текста под этим адресом — сирота (как при склейке).
            BookCache.remove(act, r.uri.toUri())
        }
        Diag.log(act, "shelf", "запись без файла убрана вручную: ${dead.size} шт")
        announceDeadRecords(dead)
        refresh()
    }

    /** Рекурсивно пройти дерево; новые книги добавить, у «безымянных»
     *  (добавлены прошлой версией по имени файла) дозаполнить настоящее
     *  название и автора из содержимого, битые кодировки заголовков — починить.
     *  [deadTwins] — записи, за которыми файла нет по старому адресу: скан берёт
     *  их список и, найдя тот же файл заново, переписывает адрес (см. ниже).
     *  В итоге отдаём и число пропущенных по метке «не возвращать при скане»:
     *  без него «добавлено 0» неотличимо от «в папке пусто» (12.10.2026). */
    private fun scanFolderWithMeta(deadTwins: MutableList<BookRecord>): ScanReport {
        // 29.10.2026: починка «пустых» строк полки — до всякого скана, потому что
        // такая запись может быть и единственной, а папка при этом недоступна.
        fixRecordNames()
        val treeStr = treeUri() ?: return ScanReport(0, 0)
        val tree = treeStr.toUri()
        val treeDocId = DocumentsContract.getTreeDocumentId(tree)
        val found = ArrayList<Pair<String, String>>() // (documentId, name)
        collectDocuments(tree, treeDocId, found, 0)
        // 29.10.2026: сколько файлов скан вообще увидел. По этому числу сразу видно,
        // «скан не нашёл» или «нашёл и не добавил»: без него жалоба «книги в папке
        // есть, а на полке нет» разбирается только догадками.
        Diag.log(act, "shelf", "скан: в папке книжных файлов ${found.size}")
        // 29.10.2026, найдено по журналу: разрешение на папку книг у приложения
        // БЫЛО ОТОЗВАНО системой («Permission Denial: opening provider
        // ExternalStorageProvider … requires that you obtain access using
        // ACTION_OPEN_DOCUMENT»). Скан видит НОЛЬ файлов, а полка живёт старыми
        // записями — отсюда «в папке книг больше, чем на полке».
        // Если доступ ко всем файлам у приложения есть, читаем папку напрямую с
        // диска: это не требует разрешения на папку и чинит полку без того, чтобы
        // Серж заново выбирал папку в системном окне.
        if (found.isEmpty()) {
            val tp0 = treeResolver()
            if (tp0 != null && AllFiles.granted(act)) {
                Diag.log(
                    act, "shelf",
                    "скан: папку через систему не читаю (нет разрешения) — читаю её " +
                        "напрямую с диска: ${tp0.dir.path}"
                )
                return scanByFiles(tp0)
            }
            Diag.log(act, "shelf", "скан: папку прочитать не удалось, и доступа ко всем файлам нет")
        }
        // Папку книг в виде пути и её document id ищем один раз на весь скан:
        // по ним узнаём, за какой мёртвой записью тот же файл (см. ниже).
        val tp = treeResolver()
        val hidden = prefs.getStringSet(BookDelete.KEY_HIDDEN, null) ?: emptySet()
        val hiddenPaths = prefs.getStringSet(BookDelete.KEY_HIDDEN_PATHS, null) ?: emptySet()
        // Сколько раз каждое имя встречается в папке: по имени чиним адрес только
        // когда оно одно на всю папку (см. takeDeadTwin).
        val nameCounts = HashMap<String, Int>()
        for ((_, n) in found) {
            val k = n.lowercase(Locale.ROOT)
            nameCounts[k] = (nameCounts[k] ?: 0) + 1
        }
        var added = 0
        var repaired = 0
        // Сколько документов скан не тронул из-за метки удаления (см. ниже).
        var skippedHidden = 0
        for ((docId, name) in found) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val u = uri.toString()
            val existing = BookStore.byUri(act, u)
            if (existing != null) {
                // 0.3.26: заголовки из файлов могли сохраниться с битой кодировкой
                // (кракозябры «РєР°С‡…»). Чиним запись без перечитывания файла;
                // попутно дозаполняем метаданные у записей прошлых версий.
                var upd = existing
                val fixedTitle = existing.title?.let { BookParser.unmojibake(it) }
                val fixedAuthor = existing.author?.let { BookParser.unmojibake(it) }
                // 09.10.2026: мусорное название из метаданных («(=^..^=)») чиним на
                // null тем же правилом, что и показ строки (BookRecord.usableTitle).
                if (fixedTitle != null) {
                    upd = upd.copy(title = fixedTitle.takeIf { BookRecord.usableTitle(it) })
                }
                if (fixedAuthor != null) upd = upd.copy(author = fixedAuthor)
                if (upd.title.isNullOrBlank() && upd.author.isNullOrBlank() && needsBookMeta(name)) {
                    val meta = readMeta(uri, name)
                    if (meta != null) {
                        upd = upd.copy(
                            title = meta.title?.takeIf { BookRecord.usableTitle(it) } ?: upd.title,
                            author = meta.author ?: upd.author,
                            // Файл прочитан — фиксируем и аннотацию: "" = прочитан,
                            // аннотации в нём нет (не путать с null «не проверялось»).
                            annotation = if (canHaveFileAnnotation(name)) {
                                meta.annotation ?: ""
                            } else {
                                upd.annotation
                            },
                            // msg6042: файл уже прочитан — берём и серию, если
                            // формат её несёт. "" = «проверено, серии нет».
                            series = if (BookParser.canCarrySeries(name)) {
                                meta.series ?: ""
                            } else {
                                upd.series
                            },
                            seriesNo = if (BookParser.canCarrySeries(name)) {
                                meta.seriesNo
                            } else {
                                upd.seriesNo
                            },
                        )
                    }
                }
                // msg6042: дозаполнение серии у записей прошлых версий — своя ветка,
                // потому что название с автором у них уже есть (выше не читается).
                // Только начало файла: книга бывает в десятки мегабайт, а серия
                // лежит в первых килобайтах. Проверенное (в том числе «серии нет»)
                // больше не перечитываем — иначе скан читал бы весь fb2 на каждой
                // пробежке.
                if (upd.series == null && BookParser.canCarrySeries(name)) {
                    // Без ?.let: присваивание upd внутри лямбды ломает вывод типа
                    // (smart cast «upd» невозможен — переменная в замыкании).
                    val m = readMetaHead(uri, name)
                    if (m != null) {
                        upd = upd.copy(series = m.series ?: "", seriesNo = m.seriesNo)
                    }
                }
                if (upd != existing) BookStore.upsert(act, upd)
                continue
            }
            // Файлы, которые владелец удалил из библиотеки, авто-скан не
            // возвращает: по точному uri и по реальному пути файла (запись могли
            // удалить под другим адресом — msg1347). Число пропущенного считаем:
            // о нём надо сказать вслух (см. scanResultText).
            if (docHiddenFromScan(u, hidden, hiddenPaths)) {
                skippedHidden++
                continue
            }
            // 30.09.2026 (разбор полки): за записью файла нет, а он лежит здесь
            // же — значит умер не файл, а адрес: проводник (Mixplorer и подобные)
            // выдаёт адреса, живущие ровно столько, сколько живёт его грант на
            // папку. Переписываем адрес на найденный заново и оставляем запись
            // как была: место чтения, закладки, цитаты и проценты остаются при
            // книге. Ищем по пути внутри папки книг, а если по адресу пути не
            // понять (разовый адрес на один файл) — по имени файла.
            val twin = takeDeadTwin(
                deadTwins,
                relInTree(docId, treeDocId),
                name,
                tp,
                (nameCounts[name.lowercase(Locale.ROOT)] ?: 0) == 1,
            )
            if (twin != null) {
                BookStore.changeUri(act, twin.uri, twin.copy(uri = u, name = name))
                // Разобранный текст лежал под старым адресом — запись осиротела.
                BookCache.remove(act, twin.uri.toUri())
                repaired++
                Diag.log(
                    act, "shelf",
                    "адрес книги починен (${uriTail(twin.uri)} → ${uriTail(u)}): ${twin.name}"
                )
                continue
            }
            // msg1345/1346: файл уже есть в библиотеке по file://-адресу (скачан
            // из каталога в эту же папку) — content://-копия скана не нужна.
            // Прячем документ, чтобы скан больше его не встречал, и не добавляем.
            if (skipScannedTwin(u, name)) continue
            val meta = if (needsBookMeta(name)) readMeta(uri, name) else null
            BookStore.upsert(act, BookRecord(
                uri = u,
                name = name,
                title = meta?.title,
                author = meta?.author,
                // Файл уже прочитан ради названия — заодно сохраняем аннотацию.
                // У fb2/архивов "" означает «прочитан, аннотации нет».
                annotation = if (meta != null && canHaveFileAnnotation(name)) {
                    meta.annotation ?: ""
                } else {
                    null
                },
                // msg6042: серия (только у fb2-подобных). Файл уже прочитан ради
                // названия — отдельного чтения здесь не нужно; "" = проверено,
                // серии нет.
                series = if (meta != null && BookParser.canCarrySeries(name)) {
                    meta.series ?: ""
                } else {
                    null
                },
                seriesNo = if (meta != null && BookParser.canCarrySeries(name)) meta.seriesNo else null,
                addedAt = System.currentTimeMillis(),
            ))
            added++
        }
        if (repaired > 0) {
            Diag.log(act, "shelf", "адресов книг починено при скане: $repaired")
        }
        if (skippedHidden > 0) {
            Diag.log(
                act, "shelf",
                "скан пропустил по метке «не возвращать при скане»: $skippedHidden " +
                    "(добавлено $added)"
            )
        }
        // 06.12.2026 (просьба Сержа: «пустые папки убирать самим, а пункт из меню
        // убрать»): уборка идёт и на пути через системную папку — чтобы работала
        // и без «Доступа ко всем файлам». Идём по дереву тем же запросом, что и
        // скан, и удаляем папки, где не осталось ни файлов, ни подпапок.
        val dirs = runCatching { BookDelete.sweepEmptyDirsSaf(act, tree, treeDocId) }
            .getOrElse { e ->
                Diag.log(act, "shelf", "уборка пустых папок через систему не вышла: ${e.message}")
                0
            }
        if (dirs > 0) Diag.log(act, "shelf", "скан: заодно убрал пустых папок (через систему) — $dirs")
        return ScanReport(added, skippedHidden)
    }

    /** Путь документа внутри выбранного дерева: «primary:Books/flibusta.is/x.fb2»
     *  минус «primary:Books» — то же, что путь файла от папки книг. */
    private fun relInTree(docId: String, treeDocId: String): String? {
        val prefix = treeDocId + "/"
        if (!docId.startsWith(prefix)) return null
        var rel = docId.substring(prefix.length)
        if (rel.contains('%')) rel = Uri.decode(rel)
        return rel
    }

    /** Относительный путь книги внутри папки книг по адресу её записи. Нужен,
     *  чтобы узнать тот же файл под умершим адресом. file:// — путь от папки
     *  книг; content:// — от «двоеточия» в document id: проводники зовут
     *  внутреннюю память своими метками («0A99-3BD7:Books/flibusta.is/…»), и
     *  такая метка нам ничего не говорит, а путь после неё — говорит. null —
     *  по адресу пути не понять (тогда скан сравнивает по имени файла). */
    private fun shelfRelPath(uriStr: String, tp: BookDelete.TreePaths): String? {
        val uri = runCatching { uriStr.toUri() }.getOrNull() ?: return null
        return try {
            when (uri.scheme) {
                "file" -> uri.path?.let { relUnder(tp.dir.canonicalPath, it) }
                "content" -> {
                    val doc = DocumentsContract.getDocumentId(uri) ?: return null
                    val decoded = if (doc.contains('%')) Uri.decode(doc) else doc
                    val own = relInTree(decoded, tp.treeDocId)
                    if (own != null) {
                        own
                    } else {
                        var rel = decoded.substringAfter(':', decoded).removePrefix("/")
                        val shelfName = File(tp.dir.canonicalPath).name
                        if (shelfName.isNotEmpty() && rel.startsWith("$shelfName/")) {
                            rel = rel.substring(shelfName.length + 1)
                        }
                        rel.ifEmpty { null }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Путь внутри папки [dir], если файл под ней. */
    private fun relUnder(dir: String, path: String): String? {
        val d = dir.trimEnd('/') + "/"
        return if (path.startsWith(d)) path.substring(d.length) else null
    }

    /** Забрать из [deadTwins] запись, за которой тот же файл. Сначала по пути
     *  внутри папки книг — это надёжная примета. По имени — только когда путь по
     *  адресу не понять вовсе (разовый адрес на один файл) и имя в папке одно:
     *  «download.fb2» у flibusta называется половина книг, и по одному имени
     *  легко отдать книге чужой адрес, а с ним — чужой текст под её местом
     *  чтения и закладками. Найденную запись из списка убираем: одной книге —
     *  одна починка. */
    private fun takeDeadTwin(
        deadTwins: MutableList<BookRecord>,
        rel: String?,
        name: String,
        tp: BookDelete.TreePaths?,
        nameUniqueInFolder: Boolean,
    ): BookRecord? {
        if (deadTwins.isEmpty()) return null
        if (rel != null && tp != null) {
            val byRel = deadTwins.firstOrNull {
                shelfRelPath(it.uri, tp)?.equals(rel, ignoreCase = true) == true
            }
            if (byRel != null) {
                deadTwins.remove(byRel)
                return byRel
            }
        }
        if (!nameUniqueInFolder) return null
        val byName = deadTwins.filter {
            it.name.equals(name, ignoreCase = true) &&
                (tp == null || shelfRelPath(it.uri, tp) == null)
        }
        if (byName.size != 1) return null
        deadTwins.remove(byName[0])
        return byName[0]
    }

    /** Название ищем в файле только там, где оно есть: fb2, xml, архив, epub,
     *  а также docx/odt (у них опись в docProps/core.xml и meta.xml) и html
     *  (тег title). У голого txt метаданных нет — оставляем имя файла. */
    private fun needsBookMeta(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".fb2") || lower.endsWith(".xml") ||
            lower.endsWith(".zip") || lower.endsWith(".epub") ||
            lower.endsWith(".docx") || lower.endsWith(".odt") ||
            lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")
    }

    /** Аннотацию из файла умеем доставать только у FB2-подобных форматов:
     *  сам fb2/xml и архив (внутри которого FB2). У epub аннотация сидит в
     *  OPF-разметке и здесь не разбирается. */
    private fun canHaveFileAnnotation(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".fb2") || lower.endsWith(".xml") || lower.endsWith(".zip")
    }

    /** Быстро вытащить название/автора прямо из файла (архива или fb2). */
    private fun readMeta(uri: Uri, name: String): BookParser.BookMeta? {
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        } catch (_: Exception) {
            return null
        }
        return BookParser.peekMeta(name, bytes)
    }

    /** Начало файла (не весь) — для дозаполнения серии (msg6042). Метаданные fb2
     *  лежат в первых килобайтах, а книга бывает в десятки мегабайт; читать её
     *  целиком ради одной строки нельзя. Годится только для fb2/xml: усечённый
     *  архив не разобрать, там [readMeta] (см. вызов). */
    private fun readMetaHead(uri: Uri, name: String): BookParser.BookMeta? {
        val max = BookParser.META_PREFIX
        val bytes = try {
            contentResolver.openInputStream(uri)?.use { ins ->
                val buf = ByteArray(max)
                var total = 0
                while (total < max) {
                    val n = ins.read(buf, total, max - total)
                    if (n < 0) break
                    total += n
                }
                buf.copyOf(total)
            } ?: return null
        } catch (_: Exception) {
            return null
        }
        return BookParser.peekMeta(name, bytes)
    }

    /** Скан папки книг НАПРЯМУЮ С ДИСКА (29.10.2026).
     *
     *  Зачем: разрешение на папку (SAF) система может отозвать, и тогда обычный
     *  скан видит ноль файлов — на полке остаются только старые записи. Если у
     *  приложения есть «Доступ ко всем файлам», папку можно прочитать файлами
     *  напрямую, без всяких разрешений: так книги возвращаются на полку, и Сержу
     *  не нужно заново выбирать папку в системном окне.
     *
     *  Записи делаем с адресом `file://` — по нему книга открывается так же, как
     *  скопированная в память приложения. Существующие записи не трогаем, скрытые
     *  меткой «не возвращать при скане» — пропускаем. */
    private fun scanByFiles(tp: BookDelete.TreePaths): ScanReport {
        val report = scanFilesUnder(tp.dir, "папка книг")
        // 06.12.2026 (просьба Сержа: «чтобы пустые папки убирались сами, а пункт
        // из меню убрать»): уборка пустых папок живёт ЗДЕСЬ, в обычном скане
        // папки книг. Скан и так обходит дерево — лишних запросов нет, отдельного
        // пункта меню не нужно. Молча: об этом просили один раз и навсегда.
        val dirs = runCatching { BookDelete.sweepEmptyDirs(act, tp.dir) }.getOrDefault(0)
        if (dirs > 0) Diag.log(act, "shelf", "скан: заодно убрал пустых папок — $dirs")
        return report
    }

    /** Скан ЛЮБОЙ папки напрямую с диска (файлами, без SAF): общий механизм для
     *  главной папки книг (запасный путь, 29.10.2026) и для ДОПОЛНИТЕЛЬНЫХ
     *  папок сканирования (20.11.2026, просьба Сержа). `avoidPaths` — пути,
     *  которые полка уже знает под другим адресом (главным образом когда
     *  доп. папка лежит ВНУТРИ папки книг: тот же файл не должен завестись
     *  вторым адресом). Один проход по реестру на папку, не на файл. */
    private fun scanFilesUnder(
        root: File,
        label: String,
        avoidPaths: MutableSet<String>? = null,
    ): ScanReport {
        if (!root.isDirectory) {
            Diag.log(act, "shelf", "скан по диску: $label нет на месте: ${root.path}")
            return ScanReport(0, 0)
        }
        val files = ArrayList<File>()
        runCatching {
            root.walkTopDown().maxDepth(MAX_SCAN_DEPTH + 1).forEach { f ->
                if (f.isFile && supportedFileName(f.name)) files.add(f)
            }
        }.onFailure { e ->
            Diag.log(act, "shelf", "скан по диску: $label не читается: ${e.message}")
        }
        Diag.log(act, "shelf", "скан по диску ($label): книжных файлов ${files.size}")
        val hiddenPaths = prefs.getStringSet(BookDelete.KEY_HIDDEN_PATHS, null) ?: emptySet()
        var added = 0
        var skippedHidden = 0
        var skippedTwin = 0
        for (f in files) {
            val path = runCatching { f.canonicalPath }.getOrNull() ?: f.path
            if (avoidPaths != null && path in avoidPaths) {
                skippedTwin++
                continue
            }
            avoidPaths?.add(path)
            if (path in hiddenPaths) {
                skippedHidden++
                continue
            }
            val u = Uri.fromFile(f).toString()
            if (BookStore.byUri(act, u) != null) continue
            val meta = if (needsBookMeta(f.name)) readMeta(Uri.fromFile(f), f.name) else null
            BookStore.upsert(act, BookRecord(
                uri = u,
                name = f.name,
                title = meta?.title,
                author = meta?.author,
                annotation = if (meta != null && canHaveFileAnnotation(f.name)) {
                    meta.annotation ?: ""
                } else {
                    null
                },
                series = if (meta != null && BookParser.canCarrySeries(f.name)) {
                    meta.series ?: ""
                } else {
                    null
                },
                seriesNo = if (meta != null && BookParser.canCarrySeries(f.name)) meta.seriesNo else null,
                addedAt = System.currentTimeMillis(),
            ))
            added++
        }
        Diag.log(
            act, "shelf",
            "скан по диску ($label): добавил $added, по метке пропустил $skippedHidden, " +
                "уже был на полке под своим адресом $skippedTwin",
        )
        return ScanReport(added, skippedHidden)
    }

    /** ДОПОЛНИТЕЛЬНЫЕ ПАПКИ ДЛЯ СКАНИРОВАНИЯ (20.11.2026, просьба Сержа):
     *  книги, лежащие в двух-трёх постоянных местах, должны появляться на полке
     *  сами, а не «добавить всё» из менеджера каждый раз.
     *
     *  Папки хранятся ПУТЯМИ НА ДИСКЕ ([ScanFolders]) и читаются напрямую —
     *  значит нужен «Доступ ко всем файлам»; без него говорим это в журнале и
     *  не сканируем молча. Те же правила, что у скана главной папки: только
     *  книжные расширения ([supportedFileName] — одна функция на всех), метка
     *  «не возвращать при скане» уважается, глубина та же ([MAX_SCAN_DEPTH]). */
    private fun scanExtraFolders(): ScanReport {
        val folders = ScanFolders.list(act)
        if (folders.isEmpty()) return ScanReport(0, 0)
        if (!AllFiles.granted(act)) {
            Diag.log(
                act, "shelf",
                "папок для сканирования добавлено ${folders.size}, но доступа ко всем " +
                    "файлам нет — дополнительные папки не сканирую",
            )
            return ScanReport(0, 0)
        }
        // Пути всех записей полки ОДНИМ проходом: доп. папка может лежать
        // внутри папки книг, и тот же файл уже стоит под SAF-адресом.
        val tp = BookDelete.treeResolver(act)
        val knownPaths = HashSet<String>()
        for (r in BookStore.all(act)) {
            val p = if (r.uri.startsWith("file://")) {
                runCatching { File(r.uri.toUri().path ?: "").canonicalPath }.getOrNull()
            } else {
                tp?.let { BookDelete.diskPathOf(r.uri, it) }
            }
            if (p != null) knownPaths.add(p)
        }
        var added = 0
        var hidden = 0
        for (path in folders) {
            // knownPaths пополняется прямо в обходе (scanFilesUnder): соседняя
            // доп. папка не должна завести тот же файл вторым адресом.
            val r = scanFilesUnder(File(path), "«${ScanFolders.name(path)}»", knownPaths)
            added += r.added
            hidden += r.skippedHidden
        }
        return ScanReport(added, hidden)
    }

    /** Починить записи, у которых имя файла потеряно (29.10.2026).
     *
     *  Жалоба Сержа: «одна книга идёт пустая в списке». Причина: у книги «Мёртвый
     *  ход» в записи осталась заглушка «book» — так бывает, когда при добавлении
     *  система не отдала имя файла (`queryDisplayName` вернул null, код подставил
     *  «book»). Расширения у такого имени нет, а значит и настоящее имя потеряно:
     *  строка полки выходит без названия, без картинки и без вида файла.
     *  Берём имя из адреса самого файла — оно там всегда есть. */
    private fun fixRecordNames(): Int {
        // Пачка: без `batch` каждая починенная запись перезаписывала бы весь
        // `library.json` (18.12.2026, жалоба тестера на 5000 книгах: фоновый скан
        // на такой полке шёл минутами и держал реестр под замком).
        var fixed = 0
        var healed = 0
        BookStore.batch(act) {
            for (r in BookStore.all(act)) {
                var rec = r
                var changed = false
                if (!rec.name.contains('.')) {
                    val tail = runCatching {
                        Uri.decode(rec.uri.toUri().lastPathSegment ?: "")
                    }.getOrNull().orEmpty()
                    if (tail.contains('.') && tail != rec.name) {
                        rec = rec.copy(name = tail)
                        changed = true
                        Diag.log(act, "shelf", "имя книги починено по адресу: «${r.name}» → «$tail»")
                    }
                }
                // 29.10.2026, вторая жалоба Сержа: «видел ещё одну такую книгу, зашёл в
                // неё — запись обновилась». Значит у записи не было названия, пока книгу
                // не открыли. Дозаполняем сами, не дожидаясь открытия: имя-заглушка
                // («book», «download…») или название не годится для полки — читаем
                // метаданные из файла. Не больше [TITLE_HEAL_MAX] за один скан: скан не
                // должен превращаться в чтение половины библиотеки.
                val badName = rec.name.substringBeforeLast('.').length < 3 ||
                    rec.name.startsWith("download")
                val noTitle = rec.customTitle.isNullOrBlank() &&
                    (rec.title == null || !BookRecord.usableTitle(rec.title))
                if (noTitle && healed < TITLE_HEAL_MAX) {
                    val uri = runCatching { rec.uri.toUri() }.getOrNull()
                    val meta = if (uri != null) readMeta(uri, rec.name) else null
                    val t = meta?.title?.takeIf { BookRecord.usableTitle(it) }
                    if (t != null) {
                        rec = rec.copy(title = t, author = meta?.author ?: rec.author)
                        changed = true
                        healed++
                        Diag.log(act, "shelf", "название дописано из файла: «$t» (${rec.name})")
                    } else if (badName) {
                        healed++
                    }
                }
                if (changed) {
                    BookStore.upsert(act, rec)
                    fixed++
                }
            }
        }
        if (fixed > 0) Diag.log(act, "shelf", "имён и названий починено при скане: $fixed")
        return fixed
    }

    private fun collectDocuments(
        tree: Uri,
        docId: String,
        out: MutableList<Pair<String, String>>,
        depth: Int,
    ) {
        if (depth > MAX_SCAN_DEPTH) {
            // 29.10.2026: в журнал — по жалобе «в папке книг лежит больше, чем на
            // полке». Раньше выход по глубине был беззвучным, и пропажа вложенной
            // папки выглядела как «скан не работает».
            Diag.log(act, "shelf", "скан: папка глубже $MAX_SCAN_DEPTH уровней не читается: $docId")
            return
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        runCatching {
            contentResolver.query(children, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (isDir) {
                        collectDocuments(tree, id, out, depth + 1)
                    } else if (supportedFileName(name)) {
                        out.add(id to name)
                    }
                }
            }
        }.onFailure { e ->
            // 29.10.2026: молчаливый пропуск папки — это и есть «книги не попали на
            // полку»: раньше ошибку проглатывал runCatching, и причину приходилось
            // искать вопросами. Теперь она в журнале словами.
            Diag.log(
                act, "shelf",
                "скан: папку не удалось прочитать (уровень $depth, $docId): ${e.message}"
            )
        }
    }

    /** Что читалка умеет открыть. Список обязан совпадать с [BookParser.parse]
     *  и с типами, объявленными в манифесте (msg5013): если файл пришёл из
     *  чужого проводника, а расширения тут нет — человек получит отказ на
     *  ровном месте. */
    // supportedFileName — одна функция на весь файл (над классом, у browser-двери):
    // скан, менеджер и проверка выбранного файла судят об одном и том же списке
    // расширений (19.11.2026).

    // ---------------- Открытие книги ----------------

    private fun onBookPicked(uri: Uri) {
        val name = externalBookName(uri)
        if (!supportedFileName(name)) {
            // msg6148: журнал приложения узнаём отдельно — это не «неизвестный
            // формат», а файл, который мы сами и породили, и у человека есть
            // готовый путь: Настройки → «Отправить лог».
            if (name.lowercase(Locale.ROOT).endsWith(".log")) {
                toast(getString(R.string.open_format_log))
                return
            }
            // msg4853: про форматы, которые мы осознанно не читаем (mobi/rtf/
            // doc…), говорим правду — иначе «формат не поддерживается» звучит
            // как «файл битый», хотя он целый, просто не для нас.
            val bad = unreadableExt(name)
            toast(
                if (bad != null) getString(R.string.open_format_unreadable, bad.uppercase(Locale.ROOT))
                else getString(R.string.unsupported_format)
            )
            return
        }
        val tree = treeUri()?.let { it.toUri() }
        // Книга уже в библиотеке (в папке книг или в памяти приложения) — читаем
        // её на месте: копировать нечего.
        if (LibraryImport.inside(act, uri, tree)) {
            // 07.11.2026 (журнал тестера): «на месте» — не значит «по чужой
            // ссылке». Проводник присылает обычный content://…/document/…, а он
            // живёт до перезапуска; в записи оставался именно он, и потом полка
            // говорила «файла нет». Переписываем на адрес через наше дерево —
            // файл тот же, грант наш и постоянный. Не вышло — забираем копию:
            // копия лучше мёртвой записи.
            val durable = tree?.let { LibraryImport.throughTree(uri, it) } ?: uri
            if (durable == uri && uri.scheme == "content" && tree != null) {
                startImport(uri, name)
                return
            }
            addAndOpen(durable, name)
            return
        }
        // Книга снаружи (чужой проводник, Telegram, письмо). 30.09.2026, просьба
        // Сержа: «ничего не спрашивать, добавлять автоматически в библиотеку и
        // читать уже из библиотеки». Чужую ссылку больше не берём даже с долгим
        // разрешением: она живёт до перезапуска, и книга «пропадала» из полки.
        // Забираем копию в папку книг.
        val clean = LibraryImport.cleanName(name)
        val same = BookStore.all(act).firstOrNull { it.name.equals(clean, ignoreCase = true) }
        if (same != null && BookStore.openable(act, same.uri)) {
            toast(getString(R.string.already_in_library))
            openReader(same)
            return
        }
        startImport(uri, name)
    }

    /** Копирование снаружи: в папку книг; не вышло и нужен доступ — просим его. */
    private fun startImport(uri: Uri, name: String) {
        if (importBusy) return
        importBusy = true
        toast(getString(R.string.external_copying))
        val tree = treeUri()?.let { it.toUri() }
        Thread {
            val res = runCatching { LibraryImport.import(act, uri, tree, name) }
            act.runOnUiThread {
                importBusy = false
                val placed = res.getOrNull()
                if (placed != null) {
                    addAndOpen(placed.uri, placed.name)
                    return@runOnUiThread
                }
                val needAccess = res.exceptionOrNull() is LibraryImport.NeedAccess
                if (needAccess) {
                    // Папку книг без «Доступа ко всем файлам» не записать: просим
                    // доступ и повторяем копирование, когда человек вернётся.
                    pendingImport = uri to name
                    AllFiles.ask(act, getString(R.string.all_files_copy_explain))
                } else {
                    startInternalImport(uri, name)
                }
            }
        }.start()
    }

    /** Папка книг не приняла файл (или доступа так и нет) — копия в память
     *  приложения: книга всё равно окажется на полке. */
    private fun startInternalImport(uri: Uri, name: String) {
        toast(getString(R.string.external_copy_internal))
        Thread {
            val copy = runCatching { LibraryImport.copyInternal(act, uri, name) }.getOrNull()
            act.runOnUiThread {
                if (copy == null) toast(getString(R.string.external_copy_failed))
                else addAndOpen(copy.uri, copy.name)
            }
        }.start()
    }

    // 30.09.2026: прежние две функции — «взять долгое разрешение на чужую ссылку»
    // (tryPersist) и «копия во внутреннюю память» (copyExternal) — убраны. Ссылку
    // больше не берём вовсе: она живёт до перезапуска, и книга пропадала с полки.
    // Копированием занимается LibraryImport: сначала папка книг, потом память.

    /** Книга снаружи: в библиотеку и в читалку — общий путь для ссылки и копии. */
    private fun addAndOpen(uri: Uri, name: String) {
        val u = uri.toString()
        val existing = BookStore.byUri(act, u)
        if (existing != null) {
            toast(getString(R.string.already_in_library))
            openReader(existing)
            return
        }
        // 07.11.2026 (журнал тестера): книга уже была на полке, но под МЁРТВЫМ
        // адресом — ссылкой чужого проводника, которая умерла вместе с грантом.
        // Человек принёс ту же книгу заново: адрес переписываем, а запись
        // оставляем. Место чтения, статус, закладки и цитаты принадлежат книге, а
        // не ссылке. Скан папки лечит такие записи так же (deadTwins), но ему
        // нужен файл в папке, а здесь книгу принесла рука.
        val clean = LibraryImport.cleanName(name)
        val dead = BookStore.all(act).firstOrNull {
            it.name.equals(clean, ignoreCase = true) && !BookStore.openable(act, it.uri)
        }
        if (dead != null) {
            runCatching { BookCache.remove(act, dead.uri.toUri()) }
            BookStore.changeUri(act, dead.uri, dead.copy(uri = u))
            Diag.log(act, "shelf", "адрес книги переписан (прежний был мёртв): ${dead.name}")
            Vibra.confirm(act)
            openReader(dead.copy(uri = u))
            return
        }
        val rec = BookRecord(uri = u, name = name, addedAt = System.currentTimeMillis())
        BookStore.upsert(act, rec)
        toast(getString(R.string.book_added))
        Vibra.confirm(act)
        openReader(rec)
    }

    private fun openReader(rec: BookRecord) {
        // Файла нет — в читалку не пускаем: раньше человек попадал на непонятную
        // ошибку внутри (жалоба Сержа 12.10.2026). Проверка та же, что у кнопки
        // «Продолжить» (BookStore.openable): file:// — файл на месте, content:// —
        // документ открывается. Тот же путь и у списка «недавние книги» — они зовут
        // эту же функцию.
        if (!BookStore.openable(act, rec.uri)) {
            Diag.log(act, "shelf", "нажата запись без файла: ${rec.name}")
            askRemoveDead(rec)
            return
        }
        // Первое открытие новой книги помечает её «читаю».
        if (rec.status == BookRecord.STATUS_NEW) {
            BookStore.upsert(act, rec.copy(
                status = BookRecord.STATUS_READING,
                lastOpenedAt = System.currentTimeMillis(),
            ))
        }
        // msg1468: вернулись из читалки — фокус на строку этой книги.
        pendingBookFocusUri = rec.uri
        // 28.09.2026: гасим засечку «фокус уже перенесли» — она про этот заход.
        readerFocusDone = false
        val i = Intent(act, MainActivity::class.java)
        i.putExtra(MainActivity.EXTRA_URI, rec.uri)
        i.putExtra(MainActivity.EXTRA_CHAPTER, rec.chapter)
        i.putExtra(MainActivity.EXTRA_SENTENCE, rec.sentence)
        // Читалку запускаем через Activity Result (не startActivity): так мы точно
        // знаем момент, когда она закрылась, и не гадаем по onResume.
        readerLauncher.launch(i)
    }

    private fun openLastBook() {
        // Тот же выбор, что и у текста кнопки (updateContinueButton): кнопка
        // ведёт в последнюю живую книгу, а не в ту, что показывала до удаления
        // файла (msg3202/msg3206).
        val target = BookStore.continueTarget(act, prefs.getString(MainActivity.KEY_URI, null))
        if (target == null) {
            toast(getString(R.string.continue_last_none))
            return
        }
        openReader(target)
    }

    /** msg2723/2730: долгое нажатие «Продолжить» — список последних открывавшихся
     *  книг (кроме текущей последней — её открывает обычный тап). Выбор книги
     *  ведёт в неё тем же путём, что и строка полки. Нет других недавних —
     *  короткая подсказка вместо пустого диалога. */
    private fun showRecentBooks() {
        val exclude = prefs.getString(MainActivity.KEY_URI, null)
        val recent = BookStore.recent(act, exclude, 5)
        if (recent.isEmpty()) {
            toast(getString(R.string.recent_books_empty))
            return
        }
        val names = recent.map { r ->
            val author = r.author?.takeIf { it.isNotBlank() }
            if (author == null) r.displayTitle else r.displayTitle + " — " + author
        }
        val dlg = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.recent_books_title)
            .setItems(names.toTypedArray()) { _, which -> openReader(recent[which]) }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
    }

    private fun queryDisplayName(uri: Uri): String? =
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        }

    /** msg4853: имя файла, пришедшего от чужого приложения (msg4853). Беда в
     *  том, что имени с расширением может не быть вовсе: провайдер отдаёт
     *  content://…/document/1234, а расширение живёт только в mime-типе. Тогда
     *  достраиваем его по типу — иначе книга отсекалась бы как «неизвестный
     *  формат», хотя открылась бы. Читалка определяет формат по расширению
     *  имени (BookParser.parse), поэтому имя с типом — рабочий ключ. */
    private fun externalBookName(uri: Uri): String {
        val raw = queryDisplayName(uri) ?: uri.lastPathSegment ?: "book"
        if (supportedFileName(raw)) return raw
        // msg6148: расширение соседнего формата — это уже ответ, а не «имени без
        // расширения не дали». Журнал приложения (.log), как и mobi/rtf/doc, по
        // mime-типу не переодеваем: иначе любой текстовый файл с чужой полки
        // становится «книгой» и уезжает на полку молча — человек ждал файл, а
        // получил книгу, которой не просил.
        val lower = raw.lowercase(Locale.ROOT)
        if (lower.endsWith(".log") || MainActivity.UNREADABLE_EXTS.any { lower.endsWith(".$it") }) return raw
        val mime: String? = try {
            contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        if (mime == null) return raw
        val ext = when {
            mime.contains("epub") -> ".epub"
            mime.contains("pdf") -> ".pdf"
            mime.contains("fb2") || mime.contains("fictionbook") -> ".fb2"
            mime.contains("wordprocessingml") -> ".docx"
            mime.contains("opendocument") -> ".odt"
            // xhtml проверяем раньше xml: его тип тоже кончается на «+xml».
            mime.contains("xhtml") -> ".xhtml"
            mime.contains("html") -> ".html"
            mime.contains("zip") -> ".zip"
            mime.contains("xml") -> ".xml"
            mime.contains("text/plain") -> ".txt"
            else -> null
        } ?: return raw
        return raw + ext
    }

    /** Расширение из списка «BookVoice это не читает» — чтобы сказать про файл
     *  правду вместо общего «формат не поддерживается» (msg4665/4853). */
    private fun unreadableExt(name: String): String? {
        val lower = name.lowercase(Locale.ROOT)
        return MainActivity.UNREADABLE_EXTS.firstOrNull { lower.endsWith(".$it") }
    }

    private fun toast(msg: String) = Toast.makeText(act, msg, Toast.LENGTH_LONG).show()

    // ---------------- Открытие файла снаружи (msg748) ----------------

    /** msg748: приложение в списке «Открыть с помощью» — пользователь нажал на
     *  поддерживаемый файл (PDF/EPUB/ZIP/TXT/FB2) в файловом менеджере, и система
     *  запустила нас с ACTION_VIEW (или ACTION_SEND из «Поделиться»). Принятый
     *  файл ведём тем же путём, что и выбор через «＋ Книга»: в библиотеку и в
     *  читалку. Неподдерживаемое расширение отсекает onBookPicked со своей
     *  подсказкой. internal: зовётся и из окна-дома, когда оно уже на вершине
     *  и внешний файл приходит в onNewIntent, а не в build (msg2799). */
    internal fun handleExternalOpen(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) return
        // msg6148: ссылка на файл приходит не всегда в data/EXTRA_STREAM — бывает,
        // что она лежит только в ClipData. Раньше мы в этом случае молча
        // выходили, и дальше холодный старт сам открывал последнюю книгу: человек
        // нажал на файл, а получил книгу — и ни слова о том, что файл не забрали.
        val uri = fileUri(intent)
        // Внешний запуск гасит авто-открытие последней книги в любом случае: шли
        // за файлом, а не за продолжением чтения.
        launchWasExternal = true
        if (uri == null) {
            Diag.log(act, "activity", "файл снаружи не получен: $action")
            toast(getString(R.string.external_no_file))
            return
        }
        onBookPicked(uri)
    }

    /** Ссылка на файл из чужого интента: data → EXTRA_STREAM → ClipData. */
    private fun fileUri(intent: Intent): Uri? {
        intent.data?.let { return it }
        // getParcelableExtra бросает ClassCastException, если прислали строку
        // вместо ссылки (чужое приложение вправе) — падать из-за этого нельзя.
        // 30.09.2026: сам вызов устарел, берём совместимый из androidx.core.
        runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }
            .getOrNull()?.let { return it }
        val clip = intent.clipData ?: return null
        for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { return it }
        return null
    }

    // ---------------- Долгое нажатие на книгу (меню) ----------------

    /** Меню книги: информация, поделиться, избранное, переименовать, статус,
     *  удалить. Короткий тап — открывает книгу, длинный — это меню.
     *
     *  29.09.2026, просьба Сержа: «Информация о книге» стоит первой, а строки с
     *  названием книги в меню больше нет. Название диктор читает на самой строке
     *  полки до нажатия, а в меню оно сбивало: пункт «Информация о книге» уезжал
     *  в середину списка, и до него надо было листать. Название книги никуда не
     *  пропало — оно первой строкой в самом окне информации. */
    private fun showBookMenu(rec: BookRecord, extra: Pair<String, () -> Unit>? = null) {
        // 23.11.2026 (просьба Сержа): менеджер файлов дописывает СВОЙ последний
        // пункт («удалить файл») — на полке `extra` null, и там ничего лишнего.
        val acts = ArrayList(bookRowActions(rec))
        if (extra != null) acts.add(extra)
        MaterialAlertDialogBuilder(act)
            .setItems(acts.map { it.first }.toTypedArray()) { _, which ->
                // 17.12.2026: список берётся у [bookRowActions] — того же источника,
                // что и меню «Действия» диктора. Раньше здесь лежал отдельный
                // перечень по номерам, и новый пункт «докачать книги серии» в меню
                // долгого нажатия не появлялся вовсе (жалоба Сержа).
                acts.getOrNull(which)?.second?.invoke()
            }
            // msg1977: «Закрыть» убрана — жест «назад»/тап мимо и так закрывает
            // меню, лишняя кнопка только плодит шум в озвучке.
            .show()
    }

    /** Файл наружу: content:// из SAF отдаём как есть с грантом на чтение,
     *  file:// (наши скачанные) — через FileProvider.
     *
     *  msg4743: FileProvider отдаёт наружу только то, что объявлено в
     *  file_paths.xml. Там был один внутренний каталог, а книги полки лежат в
     *  /storage/emulated/0/Books (и на картах памяти) — getUriForFile бросал
     *  IllegalArgumentException и ронял приложение прямо из меню книги. Корни
     *  провайдера расширены, а на путь, которого в них всё равно нет, есть
     *  запасной ход: копия в свой кэш. Падать тут больше нечем. */
    private fun shareBook(rec: BookRecord) {
        val uri = runCatching { rec.uri.toUri() }.getOrNull() ?: return
        val shareUri = if (uri.scheme == "content") {
            uri
        } else {
            val f = uri.path?.let { File(it) }
            if (f == null || !f.exists()) {
                toast(getString(R.string.book_share_missing))
                return
            }
            val provider = "$packageName.fileprovider"
            val out = runCatching {
                androidx.core.content.FileProvider.getUriForFile(act, provider, f)
            }.getOrNull() ?: shareCopy(f, provider)
            if (out == null) {
                Diag.log(act, "share", "поделиться не вышло: ${f.absolutePath}")
                toast(getString(R.string.book_share_failed))
                return
            }
            out
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeFor(rec.name)
            putExtra(Intent.EXTRA_STREAM, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.library_menu_share)))
    }

    /** Запасной путь для файла вне объявленных корней: копия в кэш приложения.
     *  Кэш чистит система, но прежние копии убираем сами — иначе книги копились
     *  бы там до перезагрузки. Не вышло — вернём null, наверху скажем словами. */
    private fun shareCopy(src: File, provider: String): Uri? = runCatching {
        val dir = File(act.cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val dst = File(dir, src.name)
        src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
        androidx.core.content.FileProvider.getUriForFile(act, provider, dst)
    }.getOrNull()

    /** Тип файла — и для «Поделиться», и для отдачи в чужие приложения. Список
     *  обязан совпадать с тем, что мы объявили в манифесте (msg5013): чужая
     *  читалка узнаёт книгу по типу, и «application/octet-stream» на PDF её бы
     *  только запутал. */
    private fun mimeFor(name: String): String = when {
        name.endsWith(".epub", true) -> "application/epub+zip"
        name.endsWith(".fb2", true) -> "application/x-fictionbook+xml"
        name.endsWith(".pdf", true) -> "application/pdf"
        name.endsWith(".txt", true) -> "text/plain"
        name.endsWith(".xml", true) -> "text/xml"
        name.endsWith(".zip", true) -> "application/zip"
        name.endsWith(".docx", true) -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        name.endsWith(".odt", true) -> "application/vnd.oasis.opendocument.text"
        name.endsWith(".html", true) || name.endsWith(".htm", true) -> "text/html"
        name.endsWith(".xhtml", true) -> "application/xhtml+xml"
        else -> "application/octet-stream"
    }

    /** Поставить/снять пометку «в избранном» (msg2555). Избранное — флаг,
     *  не статус: книга остаётся в своей статусной вкладке и добавляется/уходит
     *  из вкладки «Избранное». На полке «Избранное» снятие убирает строку из
     *  списка сразу — refresh() перестроит (как снятие «дочитана» в её вкладке). */
    private fun toggleFavorite(rec: BookRecord) {
        val fav = !rec.favorite
        BookStore.upsert(act, rec.copy(favorite = fav))
        toast(getString(if (fav) R.string.fav_added else R.string.fav_removed))
        refresh()
    }

    /** Ручное название книги (msg2559): поле ввода, сохраняем в customTitle.
     *  Своё название показывается вместо файлового имени и метаданных — на
     *  полке, в шапке читалки и при шаринге цитат (displayTitle). Сам файл и
     *  его имя на диске не трогаем. Кнопка «Убрать название» (только когда
     *  своё название есть) возвращает исходное. */
    private fun renameBook(rec: BookRecord) {
        // Поле с текущим названием (своим или из файла) — чтобы было что
        // поправить, а не писать с нуля.
        val cur = rec.customTitle?.takeIf { it.isNotBlank() } ?: rec.displayTitle
        val field = EditText(act).apply {
            setText(cur)
            setSelection(cur.length)
        }
        val b = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.rename_dialog_title)
            .setView(field)
            .setPositiveButton(R.string.rename_save) { _, _ ->
                val name = field.text?.toString()?.trim().orEmpty()
                BookStore.upsert(act, rec.copy(customTitle = name.ifBlank { null }))
                toast(getString(if (name.isBlank()) R.string.rename_removed else R.string.rename_done))
                refresh()
            }
            .setNegativeButton(R.string.dialog_close, null)
        if (!rec.customTitle.isNullOrBlank()) {
            b.setNeutralButton(R.string.rename_remove) { _, _ ->
                BookStore.upsert(act, rec.copy(customTitle = null))
                toast(getString(R.string.rename_removed))
                refresh()
            }
        }
        b.show()
    }

    private fun toggleFinished(rec: BookRecord, finished: Boolean) {
        BookStore.upsert(act, rec.copy(
            status = if (finished) BookRecord.STATUS_READING else BookRecord.STATUS_FINISHED,
        ))
        toast(getString(if (finished) R.string.status_reading else R.string.status_finished))
        refresh()
    }

    /** Окно «Информация о книге»: автор, файл, статус и внизу — аннотация
     *  (msg568). Текст аннотации живёт в записи; у старых книг (добавленных до
     *  этой версии) файл ради неё ещё не читался — догружаем в фоне, чтобы
     *  диалог не ждал чтения файла и открывался сразу.
     *
     *  Значения [BookRecord.annotation]: null = не проверялось, "" = файл
     *  прочитан, аннотации в нём нет, иначе — сам текст. */
    private fun showBookInfo(rec0: BookRecord) {
        var rec = rec0
        val scroll = ScrollView(act)
        val content = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(0))
        }
        scroll.addView(content)

        // Строка текста в окне информации. ФОКУСИРУЕМОЙ её делает не только
        // isFocusable: TalkBack по «правилу первенства» садится на первую КНОПКУ
        // окна (у нас это «Закрыть» внизу), а «пассивный» текст пропускает — и
        // тогда фокус в окне не встаёт НИ НА ЧТО (жалоба Сержа 09.10.2026:
        // «открываю информацию о книге, фокус ни на что не падает, скринридер
        // молчит»). screenReaderFocusable делает текст полноправной целью — тот же
        // приём, что у строк Настроек и окон-секций ([TabNav.focusHeader]).
        fun makeRow(text: String, muted: Boolean = false): TextView = TextView(act).apply {
            this.text = text
            textSize = 16f
            setTextColor(if (muted) Palette.DIM else Palette.INK)
            setLineSpacing(0f, 1.15f)
            isFocusable = true
            ViewCompat.setScreenReaderFocusable(this, true)
            setPadding(0, dp(8), 0, dp(4))
        }

        fun makeHeader(): TextView = TextView(act).apply {
            text = getString(R.string.book_info_annotation_title)
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Palette.ACCENT)
            isFocusable = true
            ViewCompat.setScreenReaderFocusable(this, true)
            setPadding(0, dp(14), 0, dp(4))
        }

        /** Отрисовать низ: аннотация из записи — блоком с заголовком; пусто —
         *  приглушённой строкой «нет». Поиск аннотации в интернете убран
         *  (msg1215): внешние сервисы не дают стабильного результата. */
        fun renderAnnotationArea() {
            val stored = rec.annotation
            if (!stored.isNullOrBlank()) {
                content.addView(makeHeader())
                content.addView(makeRow(stored))
            } else {
                content.addView(makeRow(getString(R.string.book_info_annotation_none), muted = true))
            }
        }

        // ПЕРВОЙ строкой — название книги (09.10.2026): заголовок окна диктор Сержа
        // не читает, а без него непонятно, о какой книге речь. Заголовок окна при
        // этом называем коротко («Информация о книге»), чтобы у тех дикторов, кто
        // его читает, не звучало дважды одно и то же.
        val titleRow = makeRow(rec.displayTitle).apply {
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        content.addView(titleRow)
        rec.author?.takeIf { it.isNotBlank() }
            ?.let { content.addView(makeRow(getString(R.string.book_info_author, it))) }
        content.addView(makeRow(getString(R.string.book_info_file, rec.name)))
        content.addView(makeRow(getString(R.string.book_info_status, statusLabel(rec.status))))

        // У epub/txt/pdf аннотации в файле не бывает — рисуем сразу; у FB2-подобных
        // с null файл читаем в фоне (иначе диалог ждал бы чтения файла).
        val canFile = canHaveFileAnnotation(rec.name)
        val fileCheckPending = rec.annotation == null && canFile
        if (!fileCheckPending) renderAnnotationArea()

        val dialog = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.library_menu_info)
            .setView(scroll)
            .setPositiveButton(getString(R.string.dialog_close), null)
            .create()
        dialog.show()
        // Фокус диктора ставим САМИ: сам он в это окно не садится (строки —
        // пассивный текст, а первым кандидатом идёт кнопка «Закрыть» внизу), и
        // человек слышал тишину. Тот же перенос, что при входе в окна-секции:
        // одна попытка, без повторов, с паузой на раскладку окна.
        TabNav.focusHeader(titleRow, 400)

        if (fileCheckPending) {
            val loading = makeRow(getString(R.string.book_info_annotation_loading), muted = true)
            loading.setPadding(0, dp(14), 0, dp(4))
            content.addView(loading)
            val uri = runCatching { rec.uri.toUri() }.getOrNull()
            Thread {
                val meta = if (uri != null) readMeta(uri, rec.name) else null
                val found = meta?.annotation?.takeIf { it.isNotBlank() }
                runOnUiThread {
                    if (act.isFinishing || act.isDestroyed || !dialog.isShowing) return@runOnUiThread
                    val idx = content.indexOfChild(loading)
                    // Если человек стоял на строке «читаю…», после замены фокус
                    // обязан переехать на новую строку: удалённая цель — это опять
                    // тишина, ровно та жалоба, с которой начали (09.10.2026).
                    val wasFocused = loading.isAccessibilityFocused()
                    content.removeView(loading)
                    rec = rec.copy(annotation = found ?: "")
                    BookStore.upsert(act, rec)
                    // Строку «читаю…» заменяем: нашли — аннотацией, нет — строкой «нет».
                    val firstNew = if (found != null) {
                        val head = makeHeader()
                        content.addView(head, idx)
                        content.addView(makeRow(found), idx + 1)
                        head
                    } else {
                        val none = makeRow(getString(R.string.book_info_annotation_none), muted = true)
                        content.addView(none, idx)
                        none
                    }
                    if (wasFocused) TabNav.a11yFocus(firstNew)
                }
            }.start()
        }
    }

    private fun confirmDelete(rec: BookRecord) {
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.book_delete_title)
            .setMessage(getString(R.string.book_delete_msg, rec.displayTitle))
            .setPositiveButton(R.string.book_delete_yes) { _, _ -> deleteBook(rec) }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    /** «Убрать с полки, файл оставить» (23.11.2026, просьба Сержа). Ядро — общее
     *  с удалением, только withFiles=false: запись снимается, файл лежит где лежал,
     *  и файл осознанно прячется от авто-скана (иначе скан вернул бы книгу на
     *  полку через минуту и просьба «убрать» означала бы ничего). Вернуть —
     *  касание файла в менеджере «Файлы» (openFile снимает метку) или долгое
     *  «Добавить в библиотеку». */
    private fun confirmUnshelve(rec: BookRecord) {
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.unshelve_title)
            .setMessage(getString(R.string.unshelve_msg, rec.displayTitle))
            .setPositiveButton(R.string.unshelf_yes) { _, _ ->
                val o = removeBook(rec, withFiles = false)
                Diag.log(
                    act, "lib",
                    "убрать с полки ${rec.name}: " +
                        if (o.removed) "запись снята, файл остался" else "не вышло — книга осталась на полке",
                )
                if (o.removed) {
                    Vibra.confirm(act)
                    toast(getString(R.string.unshelved))
                } else {
                    Vibra.error(act)
                    toast(getString(R.string.book_delete_file_stays))
                }
                refresh()
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    /** Удаление из библиотеки (msg1351 — по решению владельца стираем и файл).
     *  Сначала пробуем стереть физический файл: file:// — напрямую (AllFiles);
     *  content:// из сканируемой папки — по реальному пути, если папка
     *  сопоставлена, иначе через SAF. Файл стереть не вышло — книгу НЕ трогаем
     *  и говорим об этом: пусть остаётся на полке, а файл человек уберёт
     *  проводником (12.10.2026, решение Сержа: «если книга не удаляется — пускай
     *  она будет на полке... потом полка скажет, что книги нету, и запись удалит
     *  сама»). Прежде такую книгу убирали с полки и прятали от скана — она
     *  пропадала навсегда, хотя файл лежал в папке. */
    private fun deleteBook(rec: BookRecord) {
        val o = removeBook(rec, withFiles = true)
        Diag.log(
            act, "lib",
            "удаление книги ${rec.name}: " + when {
                !o.removed -> "файл стереть не удалось — книга осталась на полке"
                // 19.11.2026: файла уже не было (его убрали проводником или
                // переименовали) — запись снята, и это НЕ ошибка.
                o.fileWasMissing -> "файла на месте уже не было — запись снята с полки"
                o.fileGone -> "книга и файл удалены"
                else -> "книга убрана с полки, файл остался"
            }
        )
        if (o.removed) {
            Vibra.confirm(act)
            // Жалоба Сержа 19.11.2026: файла уже нет, а приложение отвечало
            // «файл стереть не удалось» и книгу не убирало. Теперь убирает и
            // говорит честно, что файла уже не было.
            toast(
                getString(
                    if (o.fileWasMissing) R.string.book_deleted_file_missing
                    else R.string.book_deleted
                )
            )
        } else {
            // Не получилось — и толчок об этом: он у нас значит «готово»/«не вышло».
            Vibra.error(act)
            val msg = getString(R.string.book_delete_file_stays)
            toast(msg)
            binding.tvTitle.showStatus(msg)
            // 07.11.2026 (жалоба тестера «удаление не происходит»): если у папки
            // книг есть только право чтения, человек будет жать «Удалить» сколько
            // угодно раз без толку. Сказать причину и дать выход — выбрать папку
            // заново: при выборе система даёт и запись.
            if (!folderWritable()) {
                askRepickFolder(
                    R.string.book_delete_no_write_title,
                    R.string.book_delete_no_write_msg,
                )
            }
        }
        refresh()
    }

    /** Есть ли у нас ПРАВО ЗАПИСИ на выбранную папку книг. Папки, выбранные
     *  прежними сборками, сохранялись «только для чтения» — с них и начинается
     *  «файл не стирается, книга возвращается на полку». */
    private fun folderWritable(): Boolean {
        val treeStr = treeUri() ?: return true
        val tree = runCatching { treeStr.toUri() }.getOrNull() ?: return true
        return contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isWritePermission
        }
    }

    /** Открывается ли выбранная папка книг ПРЯМО СЕЙЧАС — ЛЮБЫМ из двух путей.
     *  07.11.2026, просьба Сержа: «чтобы приложение спрашивало, а не молчало, что
     *  не может». Разрешение на папку система вправе отозвать, папку могли
     *  переименовать или убрать — и тогда полка просто перестаёт видеть новые
     *  книги, без единого слова. Спрашиваем не «выдан ли грант», а «открывается ли
     *  папка»: ошибка проверки не должна пугать живое приложение.
     *
     *  12.11.2026 (жалоба Сержа после обновления: «пишет, что библиотека не
     *  найдена, дайте разрешение к папке»). ПРАВИЛО: путей к папке ДВА, и проверять
     *  надо оба, прежде чем жаловаться:
     *    1) системный выбор папки (SAF, «постоянное разрешение на папку»);
     *    2) напрямую по пути на диске — работает, когда выдано «Доступ ко всем
     *       файлам» (`AllFiles.granted`).
     *  Прежде смотрели ТОЛЬКО в (1). Прошивка при обновлении приложения снимает
     *  «все файлы», постоянного разрешения на папку у человека может не быть вовсе
     *  — и приложение объявляло «нет доступа», даже не постучавшись вторым путём.
     *  В журнале после такого сообщения не было ни одной строки о сканировании.
     */
    private fun folderReachable(tree: Uri): Boolean {
        val viaSaf = runCatching {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree),
            )
            contentResolver.query(
                kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
            )?.use { true } ?: false
        }.getOrDefault(false)
        if (viaSaf) {
            Diag.log(act, "shelf", "папка книг открывается: через системный выбор папки")
            return true
        }
        val viaDisk = runCatching {
            if (!AllFiles.granted(act)) return@runCatching false
            val dir = AllFiles.resolveDir(act, tree) ?: return@runCatching false
            // canRead() у чужих папок врёт, поэтому пробуем прочитать содержимое:
            // пустая папка — тоже «открывается».
            dir.isDirectory && (dir.list() != null)
        }.getOrDefault(false)
        Diag.log(
            act, "shelf",
            "папка книг: системный выбор папки не отвечает, напрямую по пути " +
                (if (viaDisk) "открывается" else "тоже нет") +
                " (доступ ко всем файлам: " +
                (if (AllFiles.granted(act)) "есть" else "нет") + ")",
        )
        return viaDisk
    }

    /** Объяснить словами, почему действие не вышло, и предложить починить это
     *  одним касанием: повторно выбрать ту же самую папку. */
    private fun askRepickFolder(titleRes: Int, messageRes: Int) {
        MaterialAlertDialogBuilder(act)
            .setTitle(titleRes)
            .setMessage(messageRes)
            .setPositiveButton(R.string.folder_repick_btn) { _, _ ->
                act.openTreePicker { uri -> if (uri != null) onFolderPicked(uri) }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    /** Ядро удаления (msg1351, msg5947) переехало в [BookDelete] 07.10.2026: тот
     *  же вопрос понадобился читалке («книга дочитана — удалить?»), а две копии
     *  такого кода однажды разошлись бы. Здесь только вызов. */
    private fun removeBook(rec: BookRecord, withFiles: Boolean): BookDelete.Outcome =
        BookDelete.book(act, rec, withFiles)

    /** Один шаг пачкой по всем трём журналам полки: реестр, метки «не возвращать при
     *  скане» и память убранного пишутся ОДИН раз на весь цикл (19.12.2026, замер на
     *  5008 записях: каждая снятая книга тянула свою перезапись `library.json`, свою
     *  перезапись настроек и свою строку журнала — на «очистить вкладку» это вешало
     *  главную нитку на секунды, а человек называл это «читалка падает»). */
    private fun <T> shelfBatch(block: () -> T): T =
        RemovedLog.batch(act) {
            BookDelete.batch(act) {
                BookStore.batch(act, block)
            }
        }

    /** Проигравший дубль (msg1333/1336): файл-копию убираем с диска и говорим,
     *  вышло ли; метку «не возвращать при скане» ставит вызывающий ОДНИМ разом по
     *  всей пачке (см. [hideManyFromScan]) — иначе на каждой книге уходила
     *  перезапись всего файла настроек. Файл стереть не вышло — не прячем:
     *  скрывать то, что лежит на диске, и есть та ошибка, из-за которой книги
     *  пропадали с полки. */
    private fun deleteDupFile(uriStr: String): Boolean {
        val uri = runCatching { uriStr.toUri() }.getOrNull() ?: return false
        val deleted = try {
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).delete() } ?: false
                "content" -> DocumentsContract.deleteDocument(contentResolver, uri)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
        BookCache.remove(act, uri)
        return deleted
    }

    // ——— Дубли «один файл — два адреса» (msg1345/1346) ———

    // Сопоставление папки-дерева с каталогом на диске живёт в [BookDelete]
    // (см. ниже); им же распознаём одну книгу под двумя адресами.

    /** Обновить данные строк полки по месту (msg4356): после возврата из книги
     *  записи в реестре уже свежие, а строки — от прошлой сборки. Пересборка
     *  полки тут запрещена (L1b: сдвинула бы фокус), поэтому меняем только
     *  содержимое изменившихся строк, порядок и позиции не трогаем. */
    private fun refreshRowsInPlace() {
        val fresh = BookStore.all(act).associateBy { it.uri }
        if (fresh.isEmpty()) return
        shownRecords = shownRecords.map { fresh[it.uri] ?: it }
        // 16.12.2026: группы пересобираем из свежих записей — иначе заголовок серии
        // продолжает говорить «читаю книгу 2» и старый счёт, хотя книгу дочитали, а
        // после переключения галочки «собирать серии» полка осталась бы в прошлом
        // виде. DiffUtil трогает только изменившиеся строки, поэтому правило L1b (не
        // пересобирать полку после возврата из книги, чтобы не сдвинуть фокус) не
        // нарушается.
        lastSorted = lastSorted.map { fresh[it.uri] ?: it }
        if (!seriesGrouping()) {
            adapter.updateInPlace(fresh)
        } else if (renderedGrouping) {
            rebuildShelf()
        } else {
            adapter.updateInPlace(fresh)
            rebuildShelf()
        }
        updateContinueButton()
    }

    /** Хвост адреса записи для диагностики (схема + последний сегмент): по нему
     *  видно, один файл лежит в библиотеке под двумя адресами или это две разные
     *  книги с одинаковым названием (msg4348). */
    private fun uriTail(uriStr: String): String {
        val u = runCatching { uriStr.toUri() }.getOrNull() ?: return "?"
        return "${u.scheme}:…/" + (u.lastPathSegment ?: "?").takeLast(40)
    }

    // Сопоставление папки книг с каталогом на диске и реальный путь файла по uri
    // переехали в [BookDelete] 07.10.2026 (нужны и удалению, и читалке).
    private fun treeResolver(): BookDelete.TreePaths? = BookDelete.treeResolver(act)

    private fun diskPathOf(uriStr: String, tp: BookDelete.TreePaths): String? =
        BookDelete.diskPathOf(uriStr, tp)

    private fun hideFromScan(uriStr: String) = BookDelete.hideFromScan(act, uriStr)

    /** Метка «не возвращать при скане» пачкой: одна перезапись настроек на все
     *  склеенные записи показа полки (18.12.2026, жалоба тестера на 5000 книгах). */
    private fun hideManyFromScan(uris: Collection<String>) =
        BookDelete.hideManyFromScan(act, uris)

    /** Пропустить ли документ при скане: uri уже в скрытом списке, либо реальный
     *  путь файла спрятан (книгу удаляли под другим адресом). */
    private fun docHiddenFromScan(u: String, hiddenUris: Set<String>, hiddenPaths: Set<String>): Boolean {
        if (u in hiddenUris) return true
        if (hiddenPaths.isEmpty()) return false
        val tp = treeResolver() ?: return false
        val p = diskPathOf(u, tp) ?: return false
        return p in hiddenPaths
    }

    /** Склейка записей, за которыми один и тот же файл на диске. Группируем по
     *  реальному пути, оставляем самую «ценную» запись ([BookStore.betterForKeep]
     *  — ту, что с прогрессом чтения и sourceUrl), остальные убираем из реестра и
     *  прячем от скана. Файл один — с диска ничего не удаляем. Возвращает
     *  актуальный список записей. */
    private fun mergeSameFileCopies(tp: BookDelete.TreePaths): List<BookRecord> {
        val byPath = HashMap<String, MutableList<BookRecord>>()
        BookStore.all(act).forEach { r ->
            val p = diskPathOf(r.uri, tp)
            if (p != null) byPath.getOrPut(p) { ArrayList() }.add(r)
        }
        var removed = 0
        val drop = ArrayList<String>()
        for (g in byPath.values) {
            if (g.size < 2) continue
            var best = g[0]
            for (r in g) best = BookStore.betterForKeep(best, r)
            for (r in g) if (r.uri != best.uri) {
                // Снимаем ОДНИМ сохранением полки в конце (18.12.2026, жалоба
                // тестера «полка падает» на 5000 книгах): прежний `BookStore.remove`
                // на каждый дубль перетирал весь `library.json` — при пяти тысячах
                // записей это несколько мегабайт на каждую снятую строку, на
                // ГЛАВНОЙ нитке, при каждом показе полки. Тысячи дублей = десятки
                // секунд = «App isn't responding».
                drop.add(r.uri)
                // msg3081+: кэш, разобранный под удаляемым адресом, — сирота.
                BookCache.remove(act, r.uri.toUri())
                removed++
            }
        }
        if (drop.isNotEmpty()) {
            BookStore.removeAll(act, drop)
            hideManyFromScan(drop)
            Diag.log(act, "lib", "склеены дубли одной книги (тот же файл): $removed")
        }
        return BookStore.all(act)
    }

    /** При скане: файл уже в библиотеке по другому адресу (file:// скачивания) —
     *  content://-документ не добавляем, а прячем, чтобы скан не встречал его
     *  снова. Возвращает true, если документ надо пропустить. */
    private fun skipScannedTwin(contentUri: String, name: String): Boolean {
        val tp = treeResolver() ?: return false
        val contentPath = diskPathOf(contentUri, tp) ?: return false
        val hasTwin = BookStore.all(act).any { r ->
            r.uri != contentUri && diskPathOf(r.uri, tp) == contentPath
        }
        if (!hasTwin) return false
        hideFromScan(contentUri)
        Diag.log(act, "lib", "книга уже есть по file://-адресу, скан пропустил: $name")
        return true
    }

    companion object {
        /** Свайп по полке: с какой длины он считается свайпом, а не прокруткой
         *  (29.10.2026). 72 точки — примерно треть ладони; при меньшем человек
         *  чаще промахивается и листает вкладки случайно. */
        private const val SWIPE_MIN_DP = 72

        /** Сколько записей за один скан дозаполняем названием из файла         *  (29.10.2026): чтение метаданных — не бесплатное, а скан идёт на каждом
         *  открытии полки. Остальные дозаполнятся в следующие заходы. */
        private const val TITLE_HEAL_MAX = 12

        /** msg4873: файл в папке книг младше этого возраста не считаем сиротой —
         *  копия могла быть создана только что, а запись о книге ещё в пути. */
        private const val ORPHAN_AGE_MS = 60L * 60L * 1000L

        /** Когда в последний раз вслух сказали, что автобэкап не записывается
         *  (07.11.2026): чаще раза в сутки это был бы нудёж, а молчать нельзя. */
        private const val KEY_BACKUP_FAIL_TOLD = "backup_fail_told_at"
        private const val BACKUP_FAIL_TOLD_MS = 24L * 60L * 60L * 1000L

        // internal — экран настроек читает/пишет сортировку и папку в те же prefs.
        internal const val KEY_SORT = "sort"
        internal const val KEY_TREE = "tree_uri"
        internal const val SORT_TITLE = 0
        internal const val SORT_DATE = 1
        // 2 был «сначала недочитанные» — убран (msg646/649): статусы разводят
        // вкладки-фильтры, режим больше не существует, старые сохранённые 2
        // tabSort() откатывает на «по названию». «Недочитанные» вернулись
        // отдельным режимом SORT_UNFINISHED ниже — теперь как ОПЦИЯ сортировки.
        internal const val SORT_AUTHOR = 3
        internal const val SORT_LASTREAD = 4
        // msg2713/2717: гибкая сортировка по вкладкам — добавили «по размеру» и
        // «сначала недочитанные» (прочитанность). Внутри каждой — умный вторичный
        // порядок по названию (автор→название, размер→название и т.п.).
        internal const val SORT_SIZE = 5
        internal const val SORT_UNFINISHED = 6
        // msg6042: «по сериям» (Сергей). Серия есть только у fb2 — у pdf/docx её
        // брать неоткуда, такие книги уходят вниз одним блоком. Новый режим —
        // в конец: сохранённые в prefs номера прошлых версий должны читаться
        // прежними режимами (tabSort откатывает неизвестное на «по названию»).
        internal const val SORT_SERIES = 7

        // 16.12.2026 (просьба Сержа: «при 200 книгах свёрнутая серия надо искать»):
        // «серии наверху» — собранные группы встают в начало списка, книги без серии
        // — следом по названию. Это тот же список и те же группы, только порядок
        // другой, поэтому и откат — обратно любую другую сортировку.
        internal const val SORT_SERIES_TOP = 8

        /** С какого процента книгу считаем дочитанной при показе на полке
         *  (24.10.2026). Не 100: у книги, где чтение дошло до последнего
         *  предложения, процент считается по «линейке» ползунка и может быть 98-99. */
        internal const val FINISHED_PCT = 99

        // Персональная сортировка вкладки (msg2713/2717): ключ prefs «sort_tab_<mode>».
        // Ставится долгим удержанием вкладки (см. showSortDialog); пока её нет —
        // действует общая [KEY_SORT] («⋮ → Сортировка», см. showGlobalSortDialog).
        private const val KEY_SORT_TAB_PREFIX = "sort_tab_"

        /** Варианты сортировки (порядок в диалоге). */
        internal val SORT_CHOICES = intArrayOf(
            SORT_TITLE, SORT_DATE, SORT_AUTHOR, SORT_LASTREAD, SORT_SIZE, SORT_UNFINISHED,
            SORT_SERIES, SORT_SERIES_TOP,
        )

        /** Подпись варианта сортировки по его id (не по позиции в списке). */
        internal fun sortLabelRes(mode: Int): Int = when (mode) {
            SORT_DATE -> R.string.sort_date
            SORT_AUTHOR -> R.string.sort_author
            SORT_LASTREAD -> R.string.sort_lastread
            SORT_SIZE -> R.string.sort_size
            SORT_UNFINISHED -> R.string.sort_unfinished
            SORT_SERIES -> R.string.sort_series
            SORT_SERIES_TOP -> R.string.sort_series_top
            else -> R.string.sort_title
        }

        /** Ключ prefs персональной сортировки вкладки-фильтра [mode]. */
        internal fun tabSortKey(mode: Int): String = KEY_SORT_TAB_PREFIX + mode

        /** Читать сортировку для вкладки [mode]: своя → глобальная KEY_SORT → по названию. */
        internal fun tabSort(prefs: SharedPreferences, mode: Int): Int {
            val v = prefs.getInt(tabSortKey(mode), -1)
            if (v in SORT_CHOICES) return v
            val g = prefs.getInt(KEY_SORT, SORT_TITLE)
            return if (g in SORT_CHOICES) g else SORT_TITLE
        }

        // ——— Вкладки-фильтры Библиотеки (#97) ———
        // Порядок и видимость верхних вкладок задаёт экран «Вкладки библиотеки»
        // в Настройках; читает/пишет те же prefs-функции, что и полка.
        // internal: экран настроек сравнивает с ней (FILTER_ALL неснимаема) и
        // хранит активный фильтр живой Библиотеки.
        internal const val FILTER_ALL = 3
        // msg2555: «Избранное» — не статус, а пользовательский флаг favorite
        // в записи книги; фильтр по нему, поэтому у вкладки отдельный id (он не
        // пересекается со STATUS_*). Скрывается/переставляется как остальные,
        // кроме неснимаемой «Все».
        internal const val FILTER_FAV = 4
        // 19.11.2026 (просьба Сержа): вкладка «Файлы» — не фильтр реестра, а
        // менеджер папок ([FileBrowser]): «родительская папка», подпапки,
        // файлы текущей папки, и ходит за пределы папки книг, если есть
        // «Доступ ко всем файлам». id выбран свободным: не пересекается ни со
        // STATUS_*, ни с FILTER_FAV/FILTER_ALL.
        internal const val FILTER_FILES = 5

        internal const val KEY_TABS_ORDER = "lib_tabs_order"
        internal const val KEY_TABS_HIDDEN = "lib_tabs_hidden"

        /** Все вкладки в порядке по умолчанию. «Все» (FILTER_ALL) — неснимаема.
         *  «Избранное» (FILTER_FAV) — перед «Все», по умолчанию видна. */
        internal val TAB_MODES = intArrayOf(
            BookRecord.STATUS_READING, BookRecord.STATUS_NEW,
            BookRecord.STATUS_FINISHED, FILTER_FAV, FILTER_ALL, FILTER_FILES,
        )

        /** Подпись вкладки-фильтра по id режима (не по позиции в списке). */
        internal fun tabLabelRes(mode: Int): Int = when (mode) {
            BookRecord.STATUS_READING -> R.string.lib_filter_reading
            BookRecord.STATUS_NEW -> R.string.lib_filter_new
            BookRecord.STATUS_FINISHED -> R.string.lib_filter_finished
            FILTER_FAV -> R.string.lib_filter_fav
            FILTER_FILES -> R.string.lib_filter_files
            else -> R.string.lib_filter_all
        }

        /** Сохранённый порядок вкладок; мусор/неполный набор — порядок по умолчанию. */
        internal fun tabsOrder(prefs: SharedPreferences): List<Int> {
            val raw = prefs.getString(KEY_TABS_ORDER, null) ?: return TAB_MODES.toList()
            val parsed = raw.split(',').mapNotNull { it.toIntOrNull() }
            if (parsed.size != TAB_MODES.size) return TAB_MODES.toList()
            if (parsed.toSet() != TAB_MODES.toSet()) return TAB_MODES.toList()
            return parsed
        }

        /** Скрытые вкладки (номера режимов). «Все» скрыть нельзя — выпадает сама. */
        internal fun tabsHidden(prefs: SharedPreferences): Set<Int> {
            val set = prefs.getStringSet(KEY_TABS_HIDDEN, null) ?: return emptySet()
            return set.mapNotNull { it.toIntOrNull() }.filter { it != FILTER_ALL }.toSet()
        }

        /** Записать порядок и скрытые вкладки (экран «Вкладки библиотеки»). */
        internal fun saveTabs(prefs: SharedPreferences, order: List<Int>, hidden: Set<Int>) {
            prefs.edit {
                    putString(KEY_TABS_ORDER, order.joinToString(","))
                    .putStringSet(KEY_TABS_HIDDEN, hidden.map { it.toString() }.toSet())
                }
        }

        private const val MAX_SCAN_DEPTH = 5
        // Спрятанные от скана адреса и пути переехали в [BookDelete] 07.10.2026.
        private const val KEY_LIB_FILTER = "lib_filter"
        private const val KEY_LIB_VIEW = "lib_view"
        // 16.12.2026: сворачиваемые группы серий (просьба Сержа). Включено по умолчанию,
        // выключается одной галочкой в настройках.
        internal const val KEY_LIB_SERIES_GROUPS = "lib_series_groups"
        // 16.12.2026: режим «только серии» из меню «⋮» (просьба Сержа). Глобальный:
        // это способ взгляда, а не порядок, и он нужен на любой вкладке.
        internal const val KEY_LIB_ONLY_SERIES = "lib_only_series"
        /** 11.12.2026 (просьба Сержа): помнить, поставлена ли в окне «Удалить
         *  все книги» галочка «удалить и файлы». Значение — привычка человека,
         *  а не свойство одного окна, поэтому живёт в настройках. */
        private const val KEY_CLEAR_WITH_FILES = "lib_clear_with_files"

        /** Обложки карточек-сетки (23.09.2026): галочка в настройках, раздел
         *  «Библиотека и скачанные». Внутренняя, а не private: настройки пишут
         *  её из своего окна (как KEY_TREE у папки книг). По умолчанию включены —
         *  владелец просил именно обложки, а выключить их можно галочкой. */
        internal const val KEY_LIB_COVERS = "lib_covers"
        internal const val LIB_COVERS_DEFAULT = true

        /** Листание вкладок полки свайпом влево-вправо (29.10.2026, просьба
         *  Сержа: «добавь жест отключать или включать»). По умолчанию ВЫКЛЮЧЕНО
         *  (решение Сержа: «пускай будет лучше выключено по умолчанию») — жест
         *  слишком легко срабатывает случайно, а вкладки и так доступны касанием.
         *  Читается в момент жеста, поэтому галочка применяется сразу. */
        internal const val KEY_LIB_SWIPE = "lib_swipe"
        internal const val LIB_SWIPE_DEFAULT = false

        private const val GRID_COLUMNS = 2

        /** Сколько строк «полка: строка …» писать на одну сборку списка
         *  (18.12.2026, жалоба тестера на 5000 книгах): прежде писалась строка на
         *  КАЖДУЮ привязанную книгу, а это открытие файла журнала на главной нитке.
         *  Десяток-другой строк разборщику хватает, пять тысяч — вешают прокрутку. */
        private const val ROW_LOG_BUDGET = 24

        // Ставит MainActivity перед «назад в библиотеку»: полка не должна
        // перехватывать onResume как «запуск с рабочего стола» и прыгать
        // обратно в книгу.
        @Volatile
        internal var suppressNextAutoOpen = false

        // msg1468: книга, открытая в читалку. Возврат на полку ставит фокус на
        // её строку (refresh перерисовывает список и иначе фокус теряется).
        // Статик, потому что при холодном старте с авто-открытием последней
        // книги первая Библиотека finish()'ится — instance-поле не переживёт.
        @Volatile
        internal var pendingBookFocusUri: String? = null

        // Какой фильтр-вкладка сейчас открыт в живой Библиотеке (#97). С
        // 29.10.2026 скрыть можно и открытую вкладку — тогда полка встаёт на «Все»
        // ([forgetActiveFilter]); это просьба Сержа «почему нельзя скрыть
        // прочитанное».
        @Volatile
        internal var activeFilterMode: Int = FILTER_ALL

        /** Забыть выбранную вкладку-фильтр и встать на «Все» (29.10.2026).
         *
         *  Нужно, когда владелец ПРЯЧЕТ ту вкладку, которая открыта в библиотеке:
         *  прежде это запрещалось, и «Прочитанное» нельзя было убрать. Теперь
         *  прячем, а полка открывается на «Все» — не ищет спрятанную вкладку. */
        internal fun forgetActiveFilter(prefs: SharedPreferences) {
            prefs.edit { putInt(KEY_LIB_FILTER, FILTER_ALL) }
            activeFilterMode = FILTER_ALL
        }
    }
}
