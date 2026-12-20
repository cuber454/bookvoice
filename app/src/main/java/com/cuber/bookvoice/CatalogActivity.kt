package com.cuber.bookvoice

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Html
import android.text.InputType
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import androidx.appcompat.widget.SwitchCompat
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.appcompat.app.AlertDialog
import com.cuber.bookvoice.databinding.ActivityCatalogBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import java.net.URLEncoder
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isVisible

/**
 * Онлайн-каталоги книг по протоколу OPDS (v0.3.26).
 *
 * Экран «Каталоги»: список источников + управление ими. Внутри источника —
 * список-каталог как в обычных читалках: каждая строка «название + вторая
 * строка-пояснение» (её присылает сам каталог: «837 новых книг», «Новые
 * поступления за неделю»…). Раздел открывается углублением, книга — своей
 * страницей с описанием и большой кнопкой «Скачать»; у каждой книги в списке
 * есть и быстрая кнопка «Скачать» в один тап.
 *
 * Длинные списки не дробятся на экраны-страницы: когда пользователь долистывает
 * до конца, следующая страница каталога (rel="next") подгружается сама и
 * дописывается вниз — так до самого конца списка. Срабатывание — и по
 * прокрутке, и по accessibility-скроллу TalkBack (когда он упирается в конец).
 *
 * Вся работа с сетью — в фоновых потоках ([Thread]), UI дёргаем через
 * runOnUiThread.
 */
class CatalogActivity(private val act: SectionActivity) {

    companion object {
        /** Флаг в интенте окна (msg2723/2730): полка попросила открыть каталог сразу
         *  в голосовом поиске (долгое нажатие «Каталоги»). */
        const val EXTRA_VOICE_SEARCH = "extra_voice_search"

        /** 16.12.2026: полка прислала имя серии («Найти серию в каталоге» — когда
         *  лента серии не известна, потому что книгу качали не пачкой). Каталог
         *  сам вводит это слово в поиск, как только лента даст поисковый шаблон. */
        const val EXTRA_SERIES_QUERY = "extra_series_query"

        /** Пауза перед переносом диктора на первую строку ленты (08.10.2026):
         *  базовая часть плюс время на чтение сводки, знаков × этот множитель. */
        private const val FEED_FOCUS_BASE_MS = 900L
        private const val FEED_SUMMARY_MS_PER_CHAR = 55L
        private const val FEED_FOCUS_MAX_MS = 4000L

        /** Автоповтор неудачной догрузки страницы (09.10.2026, просьба Сержа:
         *  «чтобы вместо этого сообщения автоматически обновлялась»).
         *  Решение Сержа 09.10.2026 — ТРИ попытки всего: пауза 2 с, потом 5 с,
         *  и всё. Число выбрано по времени, а не «на глаз»: одна неудачная
         *  попытка занимает у каталога до 45 с (столько ждём молчания сервера),
         *  поэтому шесть повторов растягивались на минуты с висящей строкой
         *  «пробую ещё раз». Три укладываются примерно в минуту. */
        private val RETRY_DELAYS_MS = longArrayOf(2000L, 5000L)
        private const val RETRY_MAX = 2

        /** Фразу «связь пропала» говорим не чаще раза в минуту: при быстрых
         *  свайпах попытки начинаются заново, и без этого она звучала бы на
         *  каждый заход. */
        private const val RETRY_SPEAK_EVERY_MS = 60_000L
    }

    // Страница живёт В СВОЁМ окне-секции SectionActivity (редизайн msg1676+:
    // Каталоги открываются окном ПОВЕРХ полки, как книга). У страницы нет своего
    // Activity — все службы (контекст, пикеры, запуск окон, диалоги) идут через
    // окно [act]. Навигация каталога (nav/sessions) и состояние лент живут в
    // странице, пока окно открыто; с закрытием окна состояние сбрасывается.
    private lateinit var binding: ActivityCatalogBinding

    private val contentResolver get() = act.contentResolver
    private val packageName get() = act.packageName
    private val packageManager get() = act.packageManager
    private val filesDir get() = act.filesDir

    private fun getString(resId: Int, vararg formatArgs: Any): String =
        act.getString(resId, *formatArgs)

    private fun runOnUiThread(block: () -> Unit) = act.runOnUiThread(block)
    private fun startActivity(intent: Intent) = act.startActivity(intent)

    /** Текущий путь. Пуст — список каталогов; [Nv.Feed] — лента; [Nv.Book] — книга. */
    private val nav = ArrayList<Nv>()

    /** Состояние открытых лент по ключу = url первой страницы (первой в списке). */
    private val sessions = HashMap<String, FeedSession>()

    /** Возврат из ленты в корень (список каталогов): url каталога, на строку
     *  которого вернуть accessibility-фокус (msg1468). Снимается при отрисовке. */
    private var rootFocusUrl: String? = null

    /** 0.4.83 (msg7004): загрузка живёт в службе [DownloadService] — окно только
     *  спрашивает у неё, идёт ли загрузка: по этому гасим кнопки и подписываем
     *  ту, что качает. Своего состояния загрузки у окна больше нет: оно умирало
     *  вместе с окном, а служба — нет. */
    private val downloading: Boolean get() = DownloadService.running

    /** msg1264: прогресс скачивания на кнопке «Скачать». [dlButton] — эта кнопка
     *  текущей страницы книги (ставится в renderBookPage, сбрасывается там же). */
    private var dlButton: Button? = null

    /** Строка процентов ПОД кнопкой скачивания (16.10.2026, просьба Сержа:
     *  «надо сделать, чтобы когда скачивается книга проценты не проговаривались
     *  скринридером»). Кнопка — то, на чём стоит диктор, и любая смена её подписи
     *  читается вслух. Поэтому кнопка носит постоянное «Скачивание…», а проценты
     *  живут в этой строке: она ВИДНА, но для диктора её нет
     *  ([android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO]). */
    private var dlProgressRow: TextView? = null

    /** Последняя попытка скачивания — по ней повторяем загрузку после входа в
     *  библиотеку (#20): служба сообщает, что книга просит логин. */
    private var lastDlBook: OpdsItem.Book? = null
    private var lastDlFmt: OpdsFormat? = null
    // Последняя попытка пачки («вся серия/автор»): если каталог попросит вход,
    // после входа повторяем её же, как окно повторяет одиночную книгу.
    private var lastBatchFeed: String? = null
    private var lastBatchName: String? = null
    private var lastBatchKind: String = "author"
    /** Какой вид у ленты по её адресу («author»/«series»): ставим при входе по
     *  ссылке «Все книги автора/серии» со страницы книги и наследуем подлентам.
     *  От вида зависит форма папки пачки («Автор» / «Автор\Серия») — сама лента
     *  об этом молчит (23.11.2026, просьба Сержа: долгое на книге в списке
     *  автора/серии даёт меню со скачкой всей пачки). */
    private val batchKinds = HashMap<String, String>()

    /** Служебная нижняя строка ленты («Догружаю…» / кнопка повтора) — её убираем. */
    private var pendingRow: View? = null

    /** Строка состояния первой загрузки («Загружаю библиотеку…», 08.10.2026).
     *  Держим ссылкой: на неё переносим диктора, чтобы её услышали, и по ней же
     *  видим, что лента ещё не перерисована. */
    private var statusRow: View? = null

    /** Когда вслух говорили «связь пропала» (09.10.2026): не чаще раза в минуту,
     *  иначе при быстрых свайпах фраза звучит на каждый заход. */
    private var retrySpokenAt = 0L

    /** Строка-подсказка текущего экрана («Здесь пусто…»): на неё переносим
     *  диктора, когда в ленте не оказалось ни одной строки. */
    private var hintRow: View? = null

    private val currentButtons = ArrayList<Button>()

    /** msg2723/2730: окно открыли долгим нажатием «Каталоги» — ждём, когда верхняя
     *  лента станет поисковой (searchTemplate), и сами стартуем голосовой поиск.
     *  Сбрасывается, как только флаг отработан или искать стало негде. */
    private var pendingVoiceSearch = false
    // Слово поиска, пришедшее с полки («Найти серию в каталоге»).
    private var pendingSeriesQuery: String? = null

    /** msg3052/3055/3057: это окно открыто долгим нажатием «Каталоги» С ПОЛКИ —
     *  транзит ради голосового поиска. Живёт весь срок окна (в отличие от
     *  pendingVoiceSearch): пока окно не закрылось, «назад» из ЛЮБОГО уровня
     *  ведёт сразу на полку, а не на уровень выше внутри каталога. Обычный вход
     *  в Каталог (кнопка/⋮, без EXTRA_VOICE_SEARCH) этого флага не получает —
     *  там «назад» работает как раньше. */
    private var transitFromShelf = false

    /** msg4755: свой распознаватель речи — слушаем микрофон внутри приложения.
     *  [voiceFinished] гасит запоздалые колбэки: cancel() дёргает onError, а он
     *  после уже принятого результата не нужен. */
    private var recognizer: SpeechRecognizer? = null
    private var voiceFinished = true

    private val prefs by lazy { act.getSharedPreferences("reader", Context.MODE_PRIVATE) }

    /** Результат системного распознавания речи (см. startVoiceSearch, msg1421):
     *  распознанная непустая фраза уходит в поиск по каталогу (тот же путь, что
     *  у текстового окна). */
    private fun handleVoiceResult(result: ActivityResult) {
        if (result.resultCode != Activity.RESULT_OK) return
        val q = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.takeIf { it.isNotBlank() }
        if (q == null) {
            binding.root.showStatus(getString(R.string.search_voice_retry))
            return
        }
        val s = currentFeedSession()
        if (s == null) return
        // Сергей не видел введённой фразы — озвучиваем, что ищем.
        binding.root.showStatus(getString(R.string.catalog_search_voice_announce, q))
        runSearch(s, q)
    }

    private var dlDialog: AlertDialog? = null

    private val acceptFeed = "application/atom+xml, application/xml;q=0.9, */*;q=0.8"

    private sealed class Nv {
        data class Feed(val url: String, val title: String) : Nv()
        data class Book(val item: OpdsItem.Book, val sourceTitle: String) : Nv()
    }

    private class FeedSession(val url: String, title: String) {
        var title: String = title
        var searchTemplate: String? = null
        val items = ArrayList<OpdsItem>()
        var nextUrl: String? = null
        var loadingFirst = false
        var loadedOnce = false
        var loadingMore = false
        var failMsg: String? = null
        /** Сколько раз подряд не получилась догрузка страницы (09.10.2026, просьба
         *  Сержа: «сделай, чтобы вместо этого сообщения автоматически
         *  обновлялась»). По нему берём паузу до следующей попытки. */
        var retryCount = 0
        var foldersShown = false
        var booksShown = false
        var scrollY = 0
        /** Адрес строки (книги/папки), с которой ушли вниз — после возврата
         *  «Назад» на неё возвращается accessibility-фокус (msg1220). */
        var focusUrl: String? = null
        /** Жест-подсказка (долгое нажатие — скачать) озвучивается один раз. */
        var hintAnnounced = false
    }

    /** Построить страницу каталогов в контейнере [container] хоста. Зовётся один
     *  раз при первом показе вкладки; страница остаётся живой всё время (навигация
     *  nav/sessions и достроенные ленты переживают переключения). [intent] —
     *  интент, с которым запущен хост (каталог его не использует). */
    fun build(container: ViewGroup, intent: Intent?) {
        binding = ActivityCatalogBinding.inflate(act.layoutInflater)
        binding.tvTitle.markAccessibilityHeading()
        container.addView(binding.root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        OpdsPrefs.ensureDefaults(act)
        Diag.log(act, "opds", "экран каталогов, версия $versionName")
        binding.btnSearch.setOnClickListener { toggleSearchPanel() }
        // msg1421: долгий тап (под TalkBack — двойной тап-удержание) — голосовой поиск.
        // msg6175: перед микрофоном глушим экранного диктора — своё объявление
        // кнопки («Поиск. Долгое нажатие — голосовой поиск») он читает в тот же
        // миг, и этот голос уходил в уже открытый микрофон («синтезатор забивает
        // эфир»). Пауза 400 мс — чтобы interrupt() попал в речь, а не до неё.
        binding.btnSearch.setOnLongClickListener {
            val s = currentFeedSession()?.takeIf { it.searchTemplate != null }
            if (s == null) false else {
                A11y.hush(act)
                Diag.log(act, "voice", "долгое нажатие 🔍: глушу диктора, микрофон через 400 мс")
                binding.root.postDelayed({
                    if (currentFeedSession() === s) {
                        A11y.hush(act)
                        startVoiceSearch(s)
                    }
                }, 400)
                true
            }
        }
        // msg6288: framework после долгого нажатия рассылает LONG_CLICKED, и
        // диктор объявляет кнопку второй раз — уже поверх открытого микрофона.
        // Подсказка о жесте остаётся в подписи кнопки, повтор гасим.
        A11y.muteLongClickAnnouncement(binding.btnSearch)
        // msg3214: панель поиска под шапкой — поле в фокусе с клавиатурой, рядом
        // кнопки голосового ввода и «Найти».
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                searchFromField()
                true
            } else {
                false
            }
        }
        binding.btnSearchMic.setOnClickListener {
            val s = currentFeedSession()?.takeIf { it.searchTemplate != null }
            if (s != null) startVoiceSearch(s)
        }
        binding.btnSearchGo.setOnClickListener { searchFromField() }

        binding.btnMore.setOnClickListener { showCatalogMoreMenu() }
        // msg1712: шапка как в FBReader — «Назад» слева от заголовка. Работает как
        // системный «назад»: внутри каталога — уровень выше (goBack), в корне
        // «Мои каталоги» — rootBack окна на полку (suppress авто-открытия ставит
        // onDestroy, фикс 0.3.75).
        binding.btnBack.setOnClickListener { onBackKey() }
        // msg2359/2363/2371: нижняя панель каталога — «Открыть книгу: <последняя>»
        // и «Библиотека» (одно касание до полки с любого уровня). Панель на ВСЕХ
        // уровнях, включая корень «Мои каталоги».
        binding.btnCatContinue.setOnClickListener { openLastBook() }
        // msg2723/2738: долгое нажатие «Открыть книгу» — список недавних книг
        // (тот же жест, что у «Продолжить» на полке).
        binding.btnCatContinue.setOnLongClickListener {
            Vibra.confirm(act)
            showRecentBooks()
            true
        }
        // msg2445: «Библиотека» запоминает место в каталоге, чтобы вернуться в него.
        binding.btnCatLibrary.setOnClickListener { leaveToLibrary() }

        setupAutoLoad()
        // 0.4.83 (msg7004): подписываемся на ход загрузки из службы — окно
        // показывает проценты на кнопке «Скачать», пока оно открыто.
        DownloadService.watcher = downloadWatcher
        // msg2445: вернулись в Каталог — показываем запомненное место (не корень),
        // если уходили на полку из глубины каталога/со страницы книги.
        restorePosition()
        renderTop()
        // msg2723/2730, msg4917: долгое нажатие «Каталоги» на полке — открыть
        // панель поиска, когда верхняя лента готова (или обычное открытие, если
        // искать негде — в корне «Мои каталоги»). Микрофон сам не включаем.
        transitFromShelf = intent?.getBooleanExtra(EXTRA_VOICE_SEARCH, false) == true
        pendingVoiceSearch = transitFromShelf
        pendingSeriesQuery = intent?.getStringExtra(EXTRA_SERIES_QUERY)?.takeIf { it.isNotBlank() }
        if (pendingSeriesQuery != null) binding.root.post { maybeVoiceSearchAfterEntry() }
        if (pendingVoiceSearch) binding.root.post { maybeVoiceSearchAfterEntry() }
    }

    /** Окно закрывается — прячем диалог, если открыт.
     *
     *  Место в каталоге (msg2445) здесь НЕ стираем (msg4247). Окно закрывается не
     *  только при полном выходе, но и при обычном уходе на полку (кнопка
     *  «Библиотека», «назад» из корня) — и именно тогда запомненное место должно
     *  пережить закрытие. Раньше память чистилась здесь, поэтому сохранённая
     *  позиция умирала в тот же миг, и следующий вход в «Сетевые библиотеки»
     *  начинался с корня, хотя место было записано.
     *
     *  Полного выхода это не касается: место живёт в памяти процесса, а «Выход из
     *  приложения» процесс убивает (TabNav.exitApp) — начинать чистить нечего.
     *  Холодный запуск по этой же причине открывает каталог с корня (msg4266). */
    fun dispose() {
        // Окно закрывается — микрофон гасим: слушать в закрытом окне незачем.
        endRecognition()
        dlDialog?.dismiss()
        dlDialog = null
        // 0.4.83 (msg7004): отписываемся от службы загрузки. Сама загрузка при
        // этом не прекращается — она живёт в службе, уведомление остаётся.
        if (DownloadService.watcher === downloadWatcher) DownloadService.watcher = null
    }

    // ---------------- Память места в каталоге (msg2445) ----------------

    /** Уход на полку («Библиотека» нижней панели, «назад» из корня, пункт ⋮):
     *  запоминаем, где стояли, чтобы вернуться сюда при следующем входе в Каталог. */
    private fun capturePosition() {
        val feeds = ArrayList<Pair<String, String>>()
        var book: OpdsItem.Book? = null
        var src = ""
        for (n in nav) when (n) {
            is Nv.Feed -> feeds.add(n.url to n.title)
            is Nv.Book -> {
                book = n.item
                src = n.sourceTitle
            }
        }
        CatalogMemory.feeds = feeds
        CatalogMemory.topBook = book
        CatalogMemory.topBookSource = src
    }

    /** Выход на полку (кнопка «Библиотека» и равнозначные): сначала запомнить место. */
    private fun leaveToLibrary() {
        // Покидаем окно — отложенный голосовой поиск (msg2723) больше не нужен.
        pendingVoiceSearch = false
        capturePosition()
        act.rootBack()
    }

    /** Свежее открытие окна Каталога: если запомнили место (msg2445) — выкладываем
     *  в nav ленту-стек, а поверх, если стояли на странице книги, — книгу. Нижние
     *  ленты сами не грузим: поднимутся при «назад» (openFeed дотянет). Верхнюю
     *  ленту или страницу книги показывает renderTop. Память не чистим — место
     *  хранится, пока его не перезапишет следующий выход с другого уровня. */
    private fun restorePosition() {
        if (CatalogMemory.feeds.isEmpty() && CatalogMemory.topBook == null) return
        nav.clear()
        for ((url, title) in CatalogMemory.feeds) nav.add(Nv.Feed(url, title))
        CatalogMemory.topBook?.let { nav.add(Nv.Book(it, CatalogMemory.topBookSource)) }
    }

    /** Страница показана. [byTab]=true — первый показ окна (свежий вход из меню
     *  «⋮» полки).
     *
     *  28.09.2026, по документации Android: имя экрана («Каталоги», открытая лента
     *  или жанр) даёт имя панели окна — его ставит setTitle (см. SectionActivity),
     *  и диктор объявляет его сам, когда панель появляется. Свой перенос фокуса на
     *  заголовок убран: где встать в новом окне, решает служба доступности.
     *  Обычные показы (возврат из читалки, из пикера) фокус и раньше не трогали. */
    fun resume(byTab: Boolean) {
        // Возврат из читалки/пикера: обновить подпись последней книги на нижней
        // панели (место чтения/статус могли измениться).
        updateBottomBar()
    }

    /** «Назад» на странице каталогов: внутри (список/жанр/книга открыты) выходит
     *  на уровень выше через goBack(); в корне закрывает окно — возврат на полку
     *  (редизайн msg1676+: Каталоги — окно поверх, не вкладка). True — обработано
     *  (окно дальше не пускает).
     *
     *  msg3052/3055/3057/3073: если окно открыто долгим нажатием «Каталоги» с
     *  полки (транзит ради голосового поиска), «назад» с ЛЕНТЫ (список поиска /
     *  любая лента / корень) ведёт СРАЗУ на полку — не на уровень выше каталога.
     *  А «назад» со СТРАНИЦЫ КНИГИ — обычный возврат на ленту результатов, из
     *  которой её открыли (msg3073: из книги не выкидываем на полку, только со
     *  списка поиска). Место каталога (msg2445) при этом не трогаем (rootBack без
     *  capturePosition): поисковая сессия не должна перезаписывать обычную
     *  позицию, к которой человек вернётся следующим обычным входом в Каталог. */
    fun onBackKey(): Boolean {
        // msg3214: открыта панель поиска — «назад» сначала закрывает её (как в
        // читалке), на уровень выше выходим повторным «назад».
        if (searchPanelOpen()) {
            closeSearchPanel()
            return true
        }
        // msg2233: «назад» из каталога якобы выкидывает на полку/в книгу. Пишем
        // глубину: 0 = корень окна (rootBack на полку), >0 = выход на уровень выше.
        Diag.log(act, "nav", "Каталог: «назад», глубина = ${nav.size}")
        if (transitFromShelf) {
            if (nav.lastOrNull() is Nv.Book) {
                // Открыта страница книги — из неё «назад» на ленту результатов
                // (goBack сам гасит pendingVoiceSearch и перерисовывает ленту).
                Diag.log(act, "nav", "Каталог: транзит — из книги на ленту результатов")
                goBack()
            } else {
                Diag.log(act, "nav", "Каталог: транзит с полки — «назад» с ленты/корня сразу на полку")
                pendingVoiceSearch = false
                act.rootBack()
            }
            return true
        }
        if (!goBack()) {
            Diag.log(act, "nav", "Каталог: «назад» в корне — закрываю окно на полку")
            leaveToLibrary()
        }
        return true
    }

    /** True — обработано внутри (вышел на уровень выше), false — закрыть экран. */
    private fun goBack(): Boolean {
        // Пользователь сам пошёл по каталогу — отложенный голосовой поиск (msg2723)
        // гасим, чтобы не выскочил микрофон позже, когда его уже не ждут.
        pendingVoiceSearch = false
        if (nav.isEmpty()) return false
        stashScroll()
        // msg1468: уходим из ленты источника в корень — после перерисовки вернуть
        // фокус на строку этого каталога (не терять и не падать на первую).
        if (nav.size == 1 && nav.last() is Nv.Feed) {
            rootFocusUrl = (nav.last() as Nv.Feed).url
        }
        nav.removeAt(nav.size - 1)
        renderTop()
        return true
    }

    // ---------------- Меню «⋮» в шапке (msg1474) ----------------

    /** «⋮ Ещё» окна Каталога: в корне «Мои каталоги» первым идёт «Добавить
     *  каталог» (msg2371: вход в добавление переехал сюда из убранного FAB), затем
     *  «Библиотека» (прыжок на полку-дом из глубины, редизайн msg1676+),
     *  «Настройки скачивания», «Настройки программы» (msg4657),
     *  «Выход из приложения». На глубине пункт добавления
     *  не показываем (каталог уже открыт). Бывшую шестерёнку ⚙ из шапки убрали
     *  (msg1474): у настроек скачивания один вход — здесь, на странице книги —
     *  своя кнопка в потоке контента (#301). Выход — всегда последним (msg1278). */
    private fun showCatalogMoreMenu() {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (nav.isEmpty()) {  // корень «Мои каталоги»: добавить новый каталог.
            actions.add(getString(R.string.catalog_add) to { showAddDialog() })
        }
        actions.add(getString(R.string.go_library) to {  // домой: до полки.
            leaveToLibrary()  // msg2445: место каталога запоминаем перед уходом.
        })
        // 22.11.2026: не каждый каталог дарит ссылку «Все книги серии» (флибуста
        // молчит про часть книг). Если человек УЖЕ внутри списка с книгами —
        // пачку берётся сам этот список: адрес ленты есть, имя — заголовок
        // страницы. Работает в любом каталоге, не только флибусте.
        val feedNow = nav.lastOrNull() as? Nv.Feed
        val sessNow = feedNow?.let { sessions[it.url] }
        if (sessNow != null && sessNow.loadedOnce &&
            sessNow.items.any { it is OpdsItem.Book }
        ) {
            actions.add(getString(R.string.catalog_batch_row_action) to {
                batchToggle(sessNow.url, sessNow.title, "series")
            })
        }
        actions.add(getString(R.string.catalog_dl_settings_title) to { openDlSettings() })
        // 06.12.2026 (просьба Сержа): со страницы книги, которая уже скачана, —
        // сразу удалить её и с полки. Раньше надо было уйти на полку и искать там.
        // Пункт только на странице книги и только если книга правда скачана.
        val bookNow = nav.lastOrNull() as? Nv.Book
        val recNow = bookNow?.let { downloadedRecord(it.item) }
        if (recNow != null) {
            actions.add(getString(R.string.library_menu_delete) to { confirmDeleteDownloaded(recNow) })
        }
        // msg4657: «Настройки программы» — как в «⋮» полки и читалки, чтобы из
        // сетевых библиотек не приходилось идти на полку ради настроек. Окном
        // поверх каталога: закрытие возвращает в каталог. Ярлык отличается от
        // соседних «Настройки скачивания» (catalog_dl_settings_title) — на слух
        // два пункта «Настройки…» подряд путали бы. msg4693: стоит прямо перед
        // «Выходом», как во всех меню.
        actions.add(getString(R.string.settings_program) to {
            act.startActivity(Intent(act, SettingsWindowActivity::class.java))
        })
        actions.add(getString(R.string.app_exit) to { TabNav.exitApp(act) })  // msg1278: последним.
        MaterialAlertDialogBuilder(act)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()  // msg1687: без «Закрыть» — меню гасит системный «назад».
    }

    // ---------------- Низкоуровневые помощники ----------------

    private fun content(): LinearLayout = binding.content

    private fun lp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun dp(v: Int): Int = (v * act.resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(act, msg, Toast.LENGTH_LONG).show()

    private val versionName: String get() = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    /** Помнить, куда долистал текущую ленту (для возврата назад). */
    private fun stashScroll() {
        (nav.lastOrNull() as? Nv.Feed)?.let {
            sessions[it.url]?.scrollY = binding.scroll.scrollY
        }
    }

    private fun finishScrollTo(y: Int) {
        binding.scroll.post { binding.scroll.scrollTo(0, y) }
    }

    private fun currentFeedSession(): FeedSession? {
        val cur = nav.lastOrNull() as? Nv.Feed ?: return null
        return sessions[cur.url]
    }

    /** msg2723/2730: окно открыли долгим нажатием «Каталоги» — пробуем стартовать
     *  голосовой поиск. Верхняя лента ещё грузится — ждём её (сработает в
     *  fetchFirst по готовности); корень «Мои каталоги» — сами открываем верхний
     *  каталог списка (msg2779); страница книги или пустой список каталогов —
     *  искать негде, открываем как обычно и флаг гасим. */
    private fun maybeVoiceSearchAfterEntry() {
        if (!pendingVoiceSearch) return
        val cur = nav.lastOrNull()
        if (cur is Nv.Feed) {
            val s = sessions[cur.url]
            // Лента впервые грузится — searchTemplate узнаем только после ответа
            // каталога; старт возьмёт на себя fetchFirst (лента всё ещё верхняя).
            if (s == null || !s.loadedOnce) return
            pendingVoiceSearch = false
            if (s.searchTemplate != null) { delayedSearchPanel(s); maybeSeriesSearch(s) }
            return
        }
        if (cur == null) {
            // msg2779/2783: окно открыли долгим нажатием «Каталоги», а место не
            // запомнено — верх корень «Мои каталоги», искать негде. Сами открываем
            // верхний каталог списка; голосовой поиск стартанёт, когда его лента
            // загрузится и окажется поисковой (см. fetchFirst). Каталогов нет —
            // остаёмся на пустом корне, флаг гасим.
            val first = OpdsPrefs.sources(act).firstOrNull()
            if (first != null) {
                openSource(first)
                return
            }
        }
        pendingVoiceSearch = false
    }

    /** Открыть панель поиска с короткой задержкой (после озвучки ленты), только
     *  если лента [s] всё ещё верхняя — за задержку пользователь мог уйти «назад».
     *
     *  msg4917: раньше здесь стартовал микрофон — и попадал в речь экранного
     *  диктора, который в этот момент читал только что открытый экран. Лог
     *  Сергея: «микрофон слушает» через 0,7 с после ленты, «услышал: того» —
     *  слово из прочитанного объявления, а не его фраза. Теперь авто-старт
     *  открывает обычную панель поиска (как нажатие 🔍), а микрофон включается
     *  кнопкой рядом — когда владелец сам готов говорить. */
    /** Поиск по имени серии, которое прислала полка: стартует, только когда
     *  лента загрузилась и умеет искать. Молча не срабатывает второй раз. */
    private fun maybeSeriesSearch(s: FeedSession) {
        val q = pendingSeriesQuery ?: return
        if (s.searchTemplate == null) return
        pendingSeriesQuery = null
        Diag.log(act, "opds", "поиск серии с полки: «$q»")
        searchWith(s, q)
    }

    private fun delayedSearchPanel(s: FeedSession) {
        binding.root.postDelayed({
            if (currentFeedSession() === s) openSearchPanel(focusField = true)
        }, 500)
    }

    private fun isTopFeed(url: String): Boolean =
        (nav.lastOrNull() as? Nv.Feed)?.url == url


    private fun removePending() {
        pendingRow?.let { content().removeView(it) }
        pendingRow = null
    }

    private fun applyEnabled() {
        val en = !downloading
        for (b in currentButtons) b.isEnabled = en
    }

    // ---------------- msg1264: прогресс скачивания ----------------

    /** Подпись кнопки во время загрузки (без размера от сервера — просто
     *  «Скачивание…»). Число берём у службы: она одна знает, сколько прочитано.
     *  ВО ВРЕМЯ ЗАГРУЗКИ КНОПКА ЧИСЛА НЕ НОСИТ (16.10.2026): проценты в её
     *  подписи диктор читал вслух на каждом шаге. Теперь число показывает
     *  отдельная строка, скрытая от диктора ([dlProgressRow]). */
    private fun dlProgressText(): String {
        val pct = DownloadService.progress
        return if (pct >= 0) getString(R.string.catalog_dl_progress_pct, pct)
        else getString(R.string.catalog_dl_progress)
    }

    /** Постоянная подпись кнопки на время загрузки — без числа. */
    private fun dlButtonIdle(): String = getString(R.string.catalog_dl_progress)

    /** Поставить строку процентов под кнопкой (16.10.2026). Строка не фокусируется
     *  и для диктора невидима: она для глаз, а не для слуха. */
    private fun addDlProgressRow() {
        val btn = dlButton ?: return
        val host = content()
        val row = dlProgressRow ?: TextView(act).apply {
            textSize = 15f
            setPadding(dp(12), 0, dp(12), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        dlProgressRow = row
        row.text = dlProgressText()
        if (row.parent == null) {
            val at = (host.indexOfChild(btn) + 1).coerceIn(0, host.childCount)
            host.addView(row, at, lp().apply { topMargin = dp(2); bottomMargin = dp(2) })
        }
    }

    /** Убрать строку процентов (загрузка кончилась или отменена). */
    private fun clearDlProgressRow() {
        val row = dlProgressRow ?: return
        row.text = ""
        (row.parent as? ViewGroup)?.removeView(row)
        dlProgressRow = null
    }

    /** Вернуть большой кнопке обычную подпись «Скачать %формат%» — после отмены
     *  или сбоя загрузки (при удаче страница просто перерисовывается). */
    private fun restoreDlButton() {
        clearDlProgressRow()
        val cur = nav.lastOrNull()
        if (cur !is Nv.Book) return
        val key = dlFmtKey()
        val label = opdsFormatLabel(key)
        dlButton?.let { btn ->
            btn.text = getString(R.string.catalog_dl_with_fmt, label)
            btn.contentDescription = getString(R.string.catalog_dl_primary_cd)
        }
    }

    /** Ход загрузки из службы (0.4.83, msg7004). Служба зовёт это в главном
     *  потоке; окно может быть уже закрыто — тогда зовы просто не приходят. */
    private val downloadWatcher = object : DownloadService.Watcher {

        /** Проценты — только в строке под кнопкой, и её диктор не видит
         *  (16.10.2026, просьба Сержа). Прежде число стояло в подписи самой
         *  кнопки, а кнопка эта — та, на которой стоит диктор: он читал вслух
         *  каждый шаг загрузки. Вслух о ходе не говорим и теперь. */
        override fun onProgress(pct: Int) {
            if (act.isFinishing || act.isDestroyed) return
            val cur = nav.lastOrNull()
            if (cur !is Nv.Book || cur.item.url != DownloadService.bookUrl) return
            dlProgressRow?.text = dlProgressText()
        }

        /** Файл на месте: перерисовываем страницу молча — кнопка становится
         *  «Открыть в читалке». Озвучку дал тост службы, повтор не нужен. */
        override fun onFinished(title: String, uri: String, fallback: Boolean) {
            if (act.isFinishing || act.isDestroyed) return
            clearDlProgressRow()
            applyEnabled()
            val cur = nav.lastOrNull()
            if (cur is Nv.Book && cur.item.url == DownloadService.bookUrl) {
                renderBookPage(cur, announce = false)
            }
        }

        /** Библиотека просит вход (#20): спрашиваем логин и повторяем ту же
         *  загрузку — человек уже нажал «Скачать». */
        override fun onNeedLogin(url: String) {
            if (act.isFinishing || act.isDestroyed) return
            askLogin(url, wrong = OpdsAuth.hasFor(act, url)) { retryLastDownload() }
        }

        override fun onFailed(e: Throwable?) {
            if (act.isFinishing || act.isDestroyed) return
            applyEnabled()
            restoreDlButton()
        }

        override fun onCancelled() {
            if (act.isFinishing || act.isDestroyed) return
            applyEnabled()
            restoreDlButton()
        }
    }

    /** Повторить последнюю попытку скачивания (после входа в библиотеку). */
    private fun retryLastDownload() {
        val b = lastDlBook
        val fmt = lastDlFmt
        if (b != null && fmt != null) {
            downloadFormat(b, fmt)
            return
        }
        // Это была пачка («вся серия/автор») — повторяем её же. Очередь (23.11.2026)
        // сама отсеет повтор: та же лента дважды не встанет, а если она ещё и
        // качается — старт ничего не делает. Ждать конца текущей НЕ нужно.
        val feed = lastBatchFeed
        val name = lastBatchName
        if (feed != null) {
            lastBatchFeed = null
            lastBatchName = null
            DownloadService.startBatch(
                act, feed, DownloadStore.safeName(name ?: "список"), lastBatchKind,
            )
        }
    }

    // ---------------- Отрисовка верхнего уровня ----------------

    private fun renderTop() {
        val cur = nav.lastOrNull()
        val v = content()
        v.removeAllViews()
        statusRow = null
        hintRow = null
        currentButtons.clear()
        removePending()
        // msg2371: нижняя панель «Открыть книгу/Библиотека» — на ВСЕХ уровнях,
        // включая корень «Мои каталоги» (FAB «Добавить каталог» убран — вход в
        // добавление живёт в ⋮-меню корня).
        updateBottomBar()
        when (cur) {
            null -> {
                // msg1700: корень каталога — одна строка сверху «Мои каталоги».
                // Заголовок окна и внутренняя строчка дублировали друг друга;
                // внутреннюю убрали (renderSources), имя экрана живёт в tvTitle.
                binding.tvTitle.setText(R.string.catalog_sources_title)
                showSearch(false)
                renderSources()
                finishScrollTo(0)
            }
            is Nv.Feed -> {
                openFeed(cur)
            }
            is Nv.Book -> {
                renderBookPage(cur)
            }
        }
    }

    private fun showSearch(visible: Boolean) {
        binding.btnSearch.visibility = if (visible) View.VISIBLE else View.GONE
        // Лента/книга не поисковые — панель поиска тоже прячем (msg3214): она
        // жила под шапкой ради поисковой ленты, на другой странице не нужна.
        if (!visible) closeSearchPanel()
    }

    // ---------------- Нижняя панель каталога (msg2359/2363/2371) ----------------

    /** Нижний ряд быстрых действий каталога, как на полке: слева — умная кнопка
     *  последней книги «Открыть книгу: <название>» (текст как в
     *  LibraryActivity.updateContinueButton, msg2108), правее — «Библиотека»:
     *  одно касание до полки с любого уровня (rootBack окна, минуя «назад» по
     *  шагам). Панель видна на ВСЕХ уровнях, включая корень «Мои каталоги»
     *  (msg2371): везде один и тот же ряд, как и в остальном приложении. Текст и
     *  цель — общий с полкой BookStore.continueTarget (msg3202/msg3206): кнопка
     *  не исчезает, при удалённой последней книге ведёт в самую свежую из живых
     *  открывавшихся, а если открытых не осталось — остаётся видимой и активной,
     *  «Нет открытых книг» (пустой тап — тост, openLastBook). Не выключаем:
     *  неактивную кнопку скринридер свайпом пропускает (см. LibraryActivity). */
    private fun updateBottomBar() {
        binding.bottomBar.visibility = View.VISIBLE
        val target = BookStore.continueTarget(act, prefs.getString(MainActivity.KEY_URI, null))
        binding.btnCatContinue.visibility = View.VISIBLE
        binding.btnCatContinue.isEnabled = true
        binding.btnCatContinue.text = if (target == null) getString(R.string.continue_last_none)
        else getString(R.string.continue_last_with, target.displayTitle)
    }

    /** «Открыть книгу: <последняя>» с нижней панели каталога. Тот же выбор цели,
     *  что у текста кнопки (updateBottomBar / LibraryActivity.openLastBook):
     *  последняя живая книга, не та, что показывалась до удаления файла.
     *  Читалка открывается как из страницы книги каталога (EXTRA_FROM_CATALOG):
     *  «назад» из неё вернёт в каталог, а не на полку. */
    private fun openLastBook() {
        val target = BookStore.continueTarget(act, prefs.getString(MainActivity.KEY_URI, null))
        if (target == null) {
            toast(getString(R.string.continue_last_none))
            return
        }
        openInReader(target)
    }

    /** msg2723/2738: долгое нажатие «Открыть книгу» нижней панели — список недавних
     *  книг (кроме текущей последней). Выбор ведёт в книгу тем же путём, что
     *  открытие из каталога (EXTRA_FROM_CATALOG — «назад» вернёт сюда). */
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
            .setItems(names.toTypedArray()) { _, which -> openInReader(recent[which]) }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
    }

    // ---------------- Список каталогов (корень) ----------------

    private fun renderSources() {
        // msg1700: заголовок «Мои каталоги» — строка окна (tvTitle в renderTop),
        // внутренняя строчка дублировала его и убрана: список идёт сразу.
        val sources = OpdsPrefs.sources(act)
        if (sources.isEmpty()) {
            hint(getString(R.string.catalog_empty))
        }
        for (s in sources) {
            // Строка каталога без роли «кнопка» и с короткой озвучкой — только имя
            // (как строки книг в списках): «Флибуста», а не «Открыть каталог… кнопка».
            val row = addRowText(
                s.name + "\n" + s.url,
                cd = s.name,
            ) { openSource(s) }
            // Метка-адрес: по ней после возврата из ленты находим строку каталога
            // и возвращаем на неё фокус (msg1468).
            row.tag = s.url
            // Короткий тап открывает каталог; долгий — меню (изменить/удалить).
            row.setOnLongClickListener {
                vibrate(60)
                showSourceMenu(s)
                true
            }
        }
        focusRootIfReturning()
    }

    /** msg1468: вернуть accessibility-фокус на строку каталога, из ленты которого
     *  вышли «назад» в корень. Строки уже нет (каталог удалён) — падаем на первый
     *  доступный элемент списка, чтобы фокус не потерялся вовсе. Пауза 350 мс —
     *  как в focusFeedFirst: мгновенный requestFocus после перерисовки TalkBack
     *  роняет на нижние вкладки (0.3.55).
     *
     *  L1-каталог (msg1573): ПЕРЕНОС не шлём — Jieshuo игнорирует наши события
     *  (0.3.60). Вместо этого объявляем голосом, куда вернулись, и наблюдаем, где
     *  ридер осядет сам. */
    private fun focusRootIfReturning() {
        val url = rootFocusUrl ?: return
        rootFocusUrl = null
        binding.content.postDelayed({
            val v = content()
            var target: View? = null
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.tag == url && c.isFocusable && c.isShown) {
                    target = c
                    break
                }
            }
            if (target == null) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c.isFocusable && c.isVisible) {
                        target = c
                        break
                    }
                }
            }
            if (target != null) {
                target.showStatus(target.contentDescription ?: "")
            }
            TabNav.observeFocusAfter(binding.root, "возврат в корень")
        }, 350)
    }

    /** Меню долгого нажатия на каталог в списке (#53): открыть, изменить,
     *  проверить, передвинуть, удалить. «Выше/ниже» показываем, только если
     *  каталог можно сдвинуть в эту сторону. «Войти/Выйти» (#20) — только там,
     *  где вход есть или где библиотека сама его попросила. */
    private fun showSourceMenu(s: OpdsPrefs.Source) {
        val sources = OpdsPrefs.sources(act)
        val idx = sources.indexOfFirst { it.url == s.url }
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add(getString(R.string.catalog_open_short) to { openSource(s) })
        actions.add(getString(R.string.catalog_edit) to { showEditDialog(s) })
        actions.add(getString(R.string.catalog_check) to { checkSource(s) })
        if (OpdsAuth.hasFor(act, s.url)) {
            // 29.11.2026 (просьба Сержа): имя входа в меню больше НЕ показываем.
            // Телефон у него бывает в чужих руках, и «Выйти из библиотеки (имя)»
            // выдавало его логин постороннему. Сама пара логин-пароль остаётся
            // сохранённой и работает, наружу она больше не выходит. Пример с
            // настоящим именем в комментарий не пишем: репозиторий публичный.
            actions.add(getString(R.string.catalog_logout_menu) to { logoutSource(s) })
        } else if (OpdsAuth.askedBefore(act, s.url)) {
            actions.add(getString(R.string.catalog_login_menu) to { askLogin(s.url) })
        }
        if (idx > 0) {
            actions.add(getString(R.string.catalog_move_up) to { moveSource(s, -1) })
        }
        if (idx in 0 until sources.lastIndex) {
            actions.add(getString(R.string.catalog_move_down) to { moveSource(s, +1) })
        }
        actions.add(getString(R.string.catalog_remove) to { confirmRemoveSource(s) })
        MaterialAlertDialogBuilder(act)
            .setTitle(s.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    private fun moveSource(s: OpdsPrefs.Source, delta: Int) {
        OpdsPrefs.move(act, s.url, delta)
        renderTop()
        toast(getString(R.string.catalog_moved))
    }

    /** Проверка, отвечает ли адрес каталога; результат озвучиваем. */
    private fun checkSource(s: OpdsPrefs.Source) {
        toast(getString(R.string.catalog_checking, s.name))
        Thread {
            val err = OpdsNet.check(act, s.url)
            runOnUiThread {
                if (err == null) {
                    toast(getString(R.string.catalog_check_ok, s.name))
                } else {
                    toast(getString(R.string.catalog_check_fail, s.name, err))
                }
            }
        }.start()
    }

    // ---------------- Вход в библиотеку (#20, msg4240) ----------------

    /** Окошко входа: имя пользователя и пароль. Зовём, когда сервер ответил 401
     *  («Моя полка» flibusta) или когда человек сам выбрал «Войти» в меню.
     *
     *  Пароль уходит библиотеке заголовком Basic и остаётся в приватном хранилище
     *  приложения — в diag.log и в Telegram он не попадает. После входа повторяем
     *  ровно то действие, которое упёрлось в 401: [onDone] — обычно повторная
     *  загрузка той же страницы каталога. Если человек закрыл окошко, не входя
     *  (кнопка «Отмена» или «назад»), зовём [onCancel]. */
    private fun askLogin(
        url: String,
        wrong: Boolean = false,
        onDone: () -> Unit = {},
        onCancel: () -> Unit = {},
    ) {
        // Нажал «Войти» — считаем, что человек в окошке разобрался: даже если
        // логин пустой, «отменой» это не считаем.
        var handled = false
        val host = OpdsPrefs.hostOf(url)
        OpdsAuth.noteAsked(act, url)
        val user = EditText(act).apply {
            hint = getString(R.string.catalog_login_user)
            inputType = InputType.TYPE_CLASS_TEXT
            // 29.11.2026 (просьба Сержа): сохранённый логин в поле БОЛЬШЕ НЕ
            // подставляем. Телефон бывает в чужих руках, и человеку, который
            // взял его в руки, логин Сержа показывать нечего. Цена: если вход
            // пришлось просить заново, имя набирается руками; пароль и раньше
            // не подставлялся.
        }
        val pass = EditText(act).apply {
            hint = getString(R.string.catalog_login_pass)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        // Незрячему полезно уметь вернуться в поле и перечитать набранное:
        // у скрытого пароля скринридер читает «точка», у показанного — буквы.
        val show = SwitchCompat(act).apply {
            setText(R.string.catalog_login_show)
            setOnCheckedChangeListener { _, on ->
                val variation = if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_TEXT_VARIATION_PASSWORD
                pass.inputType = InputType.TYPE_CLASS_TEXT or variation
                pass.setSelection(pass.text?.length ?: 0)
            }
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(user, lp().apply { bottomMargin = dp(6) })
            addView(pass, lp().apply { bottomMargin = dp(6) })
            addView(show)
        }
        val builder = MaterialAlertDialogBuilder(act)
            .setTitle(getString(R.string.catalog_login_title, host))
            .setView(box)
            .setPositiveButton(R.string.catalog_login_ok) { _, _ ->
                handled = true
                val u = user.text?.toString()?.trim().orEmpty()
                if (u.isEmpty()) {
                    toast(getString(R.string.catalog_login_empty))
                    return@setPositiveButton
                }
                val p = pass.text?.toString().orEmpty()
                OpdsAuth.save(act, host, u, p)
                // Ни логин, ни тем более пароль в лог не пишем (#20): журнал
                // уходит тестерам, там хватает хоста.
                Diag.log(act, "opds", "вход сохранён для $host")
                toast(getString(R.string.catalog_login_saved))
                onDone()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
        val msg = ArrayList<String>()
        if (wrong) msg.add(getString(R.string.catalog_login_wrong))
        val insecure = OpdsPrefs.sources(act).any { src ->
            src.url.startsWith("http://") &&
                OpdsPrefs.hostOf(src.url).equals(host, ignoreCase = true)
        }
        if (insecure) msg.add(getString(R.string.catalog_login_insecure))
        if (msg.isNotEmpty()) builder.setMessage(msg.joinToString("\n\n"))
        val dlg = builder.create()
        dlg.setOnDismissListener { if (!handled) onCancel() }
        dlg.show()
    }

    /** Выход из библиотеки: забываем логин и пароль ТОЛЬКО этой библиотеки
     *  (06.12.2026): входы других каталогов остаются. */
    private fun logoutSource(s: OpdsPrefs.Source) {
        val host = OpdsPrefs.hostOf(s.url)
        OpdsAuth.clear(act, host)
        Diag.log(act, "opds", "вход забыт: $host")
        toast(getString(R.string.catalog_logout_done))
        renderTop()
    }

    /** Редактирование каталога: имя и адрес (#53). */
    private fun showEditDialog(s: OpdsPrefs.Source) {
        val name = EditText(act).apply {
            setText(s.name)
            hint = getString(R.string.catalog_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val url = EditText(act).apply {
            setText(s.url)
            hint = getString(R.string.catalog_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(name, lp().apply { bottomMargin = dp(6) })
            addView(url)
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.catalog_edit)
            .setView(box)
            .setPositiveButton(R.string.catalog_edit_ok) { _, _ ->
                var u = url.text?.toString()?.trim().orEmpty()
                if (u.isEmpty()) return@setPositiveButton
                if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
                if (u == "https://" || !u.contains(".") || u.startsWith("https://.")) {
                    toast(getString(R.string.catalog_bad_url))
                    return@setPositiveButton
                }
                val nm = name.text?.toString()?.trim().orEmpty()
                OpdsPrefs.update(act, s.url, nm, u)
                toast(getString(R.string.catalog_edit_saved, nm.ifBlank { OpdsPrefs.hostOf(u) }))
                renderTop()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /** Подтверждение удаления конкретного каталога (из меню долгого нажатия). */
    private fun confirmRemoveSource(s: OpdsPrefs.Source) {
        MaterialAlertDialogBuilder(act)
            .setMessage(getString(R.string.catalog_remove_ask, s.name))
            .setPositiveButton(R.string.catalog_remove_ok) { _, _ ->
                OpdsPrefs.remove(act, s.url)
                renderTop()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun openSource(s: OpdsPrefs.Source) {
        nav.add(Nv.Feed(s.url, s.name))
        renderTop()
    }

    // ---------------- Лента: открытие, первая страница ----------------

    private fun openFeed(cur: Nv.Feed) {
        val s = sessions.getOrPut(cur.url) { FeedSession(cur.url, cur.title) }
        if (s.loadedOnce) {
            renderFeedContent(s)
            // msg1468: вернулись «назад» из книги/папки — диктор встаёт на строку,
            // с которой ушли (focusAfterBack по s.focusUrl); если строки в ленте
            // уже нет — сводка и первая строка. Оба случая звучат: молчания при
            // возврате в список книг быть не должно (жалоба Сержа 09.10.2026).
            focusAfterBack(s)
            return
        }
        binding.tvTitle.text = cur.title
        showSearch(false)
        showStatusRow(getString(R.string.catalog_loading))
        if (!s.loadingFirst) fetchFirst(s)
    }

    /**
     * Строка «Загружаю…» и перенос диктора на неё (08.10.2026).
     *
     * Жалоба Сержа: «захожу в жанр, библиотека подгружается, а синтезатор молчит —
     * я не знаю, что на экране, пока не пощупаю». Причина: прежняя подсказка была
     * обычной строкой текста. Диктор о новой строке не говорит, пока её не тронешь,
     * а после очистки списка фокус и вовсе падал неизвестно куда. Поэтому строку
     * состояния СРАЗУ ставим под фокус диктора — перенос ([TabNav.a11yFocus]) читают
     * и Jieshuo, и TalkBack, в отличие от простого объявления.
     *
     * Пауза 150 мс — чтобы строка успела разложиться: перенос на невидимую цель
     * [TabNav.a11yFocus] пропускает.
     */
    private fun showStatusRow(text: String) {
        val tv = TextView(act).apply {
            this.text = text
            textSize = 15f
            setTextColor(Palette.DIM)
            setPadding(dp(4), dp(2), dp(4), dp(10))
            isFocusable = true
        }
        content().addView(tv, lp())
        statusRow = tv
        Diag.log(act, "opds", "строка загрузки: «$text»")
        tv.postDelayed({
            if (statusRow === tv && tv.isShown) TabNav.a11yFocus(tv)
        }, 150)
    }

    /**
     * Первая страница ленты пришла: говорим сводку и ставим диктора на ПЕРВУЮ
     * строку списка (08.10.2026, просьба Сержа — «чтобы он становился на
     * какую-нибудь первую загруженную книгу»).
     *
     * Почему переноса не было раньше (msg1573, «L1-каталог»): он обрывал сводку
     * ленты, и звучало только начало. Теперь пауза считается по длине сводки —
     * диктор успевает прочитать её целиком, и следом звучит первая строка.
     * Ждём не больше 4 с: дольше молчать нельзя, человек решит, что всё встало.
     *
     * Если строк нет (пустой раздел) — целимся в подсказку «Здесь пусто…».
     */
    private fun announceLoadedFeed(s: FeedSession, takeFocus: Boolean) {
        val summary = announceFeed(s)
        if (!takeFocus) return
        val target = firstFeedRow() ?: hintRow
        if (target == null) {
            Diag.log(act, "opds", "лента загружена, но ставить диктора не на что: «$summary»")
            return
        }
        TabNav.observeFocusAfter(binding.root, "вход в ленту")
        val wait = (FEED_SUMMARY_MS_PER_CHAR * summary.length + FEED_FOCUS_BASE_MS)
            .coerceIn(FEED_FOCUS_BASE_MS, FEED_FOCUS_MAX_MS)
        binding.scroll.postDelayed({
            if (currentFeedSession() !== s) return@postDelayed
            if (!target.isShown) return@postDelayed
            Diag.log(act, "opds", "ставлю диктора на первую строку ленты")
            TabNav.a11yFocus(target)
        }, wait)
    }

    /** Первая строка списка ленты — книга или папка (у них метка-адрес в tag). */
    private fun firstFeedRow(): View? {
        val c = content()
        for (i in 0 until c.childCount) {
            val v = c.getChildAt(i)
            if (v.isFocusable && v.isShown && v.tag is String) return v
        }
        return null
    }

    private fun fetchFirst(s: FeedSession) {
        s.loadingFirst = true
        Diag.log(act, "opds", "открываю ленту: ${s.url}")
        Thread {
            val r = runCatching {
                val f = OpdsNet.get(act, s.url, acceptFeed)
                OpdsParser.parse(f.finalUrl, f.bytes)
            }
            runOnUiThread {
                s.loadingFirst = false
                r.onSuccess { feed ->
                    s.title = feed.title
                    s.searchTemplate = feed.searchTemplate
                    s.items.addAll(feed.items)
                    s.nextUrl = feed.nextUrl
                    s.loadedOnce = true
                    Diag.log(
                        act, "opds",
                        "лента ок: \"${feed.title}\", записей ${feed.items.size}" +
                            ", поиск ${feed.searchTemplate != null}" +
                            ", дальше ${feed.nextUrl != null}",
                    )
                    if (isTopFeed(s.url)) {
                        renderFeedContent(s)
                        // Голосовой поиск ждёт своей очереди открыть панель — тогда
                        // перенос к первой строке не шлём: он перебил бы микрофон.
                        announceLoadedFeed(s, takeFocus = !pendingVoiceSearch)
                        // msg2723/2730: окно открыли долгим нажатием «Каталоги» — ждали
                        // именно эту ленту. Она всё ещё верхняя и поисковая — открываем
                        // панель поиска сами (msg4917: раньше стартовал микрофон).
                        if (pendingVoiceSearch) {
                            pendingVoiceSearch = false
                            if (s.searchTemplate != null) { delayedSearchPanel(s); maybeSeriesSearch(s) }
                        }
                    }
                }.onFailure { e ->
                    // 401 (#20): не «ошибка», а просьба войти — спрашиваем логин
                    // и повторяем ту же ленту. Навигация не рвётся: человек
                    // остаётся в том разделе, куда шёл («Моя полка»).
                    if (e is OpdsNeedLogin) {
                        Diag.log(act, "opds", "лента просит вход: ${s.url}")
                        askLogin(
                            e.url,
                            wrong = OpdsAuth.hasFor(act, e.url),
                            onDone = { fetchFirst(s) },
                            onCancel = { failFirst(s, e) },
                        )
                        return@onFailure
                    }
                    failFirst(s, e)
                }
            }
        }.start()
    }

    /** Первая страница ленты не открылась: забываем неудачную сессию и уходим из
     *  раздела (если всё ещё стоим в нём), сказав об этом вслух. Сюда же попадает
     *  отмена входа в библиотеку (#20) — это не «ошибка сети», и текст другой. */
    private fun failFirst(s: FeedSession, e: Throwable?) {
        sessions.remove(s.url)
        pendingVoiceSearch = false
        statusRow = null
        Diag.log(act, "opds", "лента не открылась: ${s.url} — ${e?.message}")
        if (isTopFeed(s.url)) {
            // Корневая лента не открылась — возврат в корень тоже возвращает
            // фокус на её каталог (msg1468).
            if (nav.size == 1) rootFocusUrl = s.url
            nav.removeAt(nav.size - 1)
            renderTop()
            if (e is OpdsNeedLogin) {
                toast(getString(R.string.catalog_login_cancel))
            } else {
                // 0.4.83 (msg7001): владельцу — своя фраза по причине, а не текст
                // исключения. «Сервер ответил: HTTP 403» вслух не читаем.
                toast(netText(act, e, book = false))
            }
        }
    }

    /** Сводка ленты вслух. Возвращаем сказанное: по длине текста считаем паузу до
     *  переноса диктора на первую строку ([announceLoadedFeed]). */
    private fun announceFeed(s: FeedSession): String {
        val nf = s.items.count { it is OpdsItem.Folder }
        val nb = s.items.count { it is OpdsItem.Book }
        val text = getString(R.string.catalog_announce, s.title, nf, nb)
        binding.tvTitle.showStatus(text)
        return text
    }

    /** Перерисовать ленту целиком (первый вход или возврат «Назад»). */
    private fun renderFeedContent(s: FeedSession) {
        binding.tvTitle.text = s.title
        showSearch(s.searchTemplate != null)
        val v = content()
        v.removeAllViews()
        statusRow = null
        hintRow = null
        currentButtons.clear()
        removePending()
        s.foldersShown = false
        s.booksShown = false

        val folders = s.items.filterIsInstance<OpdsItem.Folder>()
        val books = s.items.filterIsInstance<OpdsItem.Book>()
        if (folders.isNotEmpty()) {
            header(getString(R.string.catalog_sections))
            s.foldersShown = true
            for (f in folders) addFolderRow(f)
        }
        if (books.isNotEmpty()) {
            header(getString(R.string.catalog_books))
            s.booksShown = true
            for (b in books) addBookRow(b)
        }
        if (folders.isEmpty() && books.isEmpty()) {
            hint(getString(R.string.catalog_empty_feed))
        }
        maybeAnnounceBookHint(s)
        applyEnabled()
        finishScrollTo(s.scrollY)
        if (s.nextUrl != null) binding.scroll.post { prefillIfShort(s) }
        // Фокус после перерисовки ставят зовущие: focusAfterBack (возврат из
        // книги/папки) или announceLoadedFeed (первая загрузка ленты).
    }

    /** Вернуть диктора на строку (книгу/папку), с которой ушли вниз и вернулись
     *  «Назад» (msg1220). scrollY уже вернул ленту на место. Пауза 350 мс — как в
     *  focusFeedFirst: мгновенный перенос после перерисовки диктор роняет на
     *  нижние вкладки (0.3.55).
     *
     *  09.10.2026, жалоба Сержа: «выхожу из описания книги в список книг — он
     *  молчит». Причина: строка-якорь ОЗВУЧИВАЛАСЬ объявлением
     *  (`announceForAccessibility`), а объявление в момент перерисовки дерева
     *  диктор часто глотает — ровно то же, из-за чего молчал первый вход в жанр
     *  (см. «КАТАЛОГ: ЗАГРУЗКА ВСЛУХ»). Теперь на строку-якорь диктора СТАВИМ
     *  ([TabNav.a11yFocus]) — перенос читается и TalkBack, и TalkMan.
     *
     *  Если якоря в ленте не оказалось (лента перестроилась), говорим сводку и
     *  встаём на первую строку ([announceLoadedFeed]) — молчания не остаётся ни в
     *  одном случае. */
    private fun focusAfterBack(s: FeedSession) {
        val url = s.focusUrl
        s.focusUrl = null
        TabNav.observeFocusAfter(binding.root, "возврат в ленту ${s.title}")
        binding.scroll.postDelayed({
            if (url != null) {
                for (i in 0 until content().childCount) {
                    val v = content().getChildAt(i)
                    if (v.tag == url && v.isFocusable && v.isShown) {
                        Diag.log(act, "opds", "возврат в ленту: ставлю диктора на строку, с которой ушли")
                        TabNav.a11yFocus(v)
                        return@postDelayed
                    }
                }
            }
            Diag.log(act, "opds", "возврат в ленту: строки-якоря нет — говорю сводку и встаю на первую строку")
            announceLoadedFeed(s, takeFocus = true)
        }, 350)
    }

    /** Подсказку о жестах (двойной тап / долгое нажатие) озвучиваем один раз. */
    private fun maybeAnnounceBookHint(s: FeedSession) {
        if (s.hintAnnounced) return
        if (s.items.none { it is OpdsItem.Book }) return
        s.hintAnnounced = true
        binding.tvTitle.showStatus(getString(R.string.catalog_gesture_hint))
    }

    // ---------------- Строки каталога ----------------

    private fun addFolderRow(f: OpdsItem.Folder) {
        val label = if (f.note.isNullOrBlank()) f.title else f.title + "\n" + f.note
        val tv = addRowText(label) {
            stashScroll()
            currentFeedSession()?.focusUrl = f.url
            // Подлента наследует вид родительской (авторская «по алфавиту» —
            // всё тот же автор), НО только если её собственный заголовок не
            // кричит о другом виде (из авторской ленты в «Произведения серии»
            // — это уже серия, не автор) и это не разветвитель «по сериям»
            // (там каждая строка — своя серия; навязать ей «автора» — значит
            // врать в пункте меню) (23.11.2026).
            val s = currentFeedSession()
            val pk = s?.let { batchKinds[it.url] ?: guessBatchKind(it.title) }
            if (pk != null && !batchKinds.containsKey(f.url) &&
                guessBatchKind(f.title) == null && !f.title.lowercase().contains("сери")
            ) {
                batchKinds[f.url] = pk
            }
            nav.add(Nv.Feed(f.url, f.title))
            renderTop()
        }
        // Метка-адрес: по ней после возврата находим строку и возвращаем фокус.
        tv.tag = f.url
    }

    /** Строка книги в списке — это НЕ кнопка (скринридер не говорит «кнопка»):
     *  двойной тап открывает страницу книги, долгое нажатие скачивает формат по
     *  умолчанию и подтверждается короткой вибрацией. 23.11.2026 (просьба
     *  Сержа): если мы стоим в списке автора или серии, долгое открывает МЕНЮ
     *  — «Скачать эту книгу» + «Скачать все книги автора»/«Скачать всю серию»
     *  (пачка в «Автор» или «Автор\Серия»); контекста нет — прежнее мгновенное
     *  скачивание одной книги, меню из одного пункта только мешал бы. */
    private fun addBookRow(b: OpdsItem.Book) {
        val authorsLine = b.authors.filter { it.isNotBlank() }.joinToString(", ")
        val label = if (authorsLine.isEmpty()) b.title else b.title + "\n" + authorsLine
        val tv = addRowText(label) {
            openBook(b, currentFeedSession())
        }
        // Метка-адрес: по ней после возврата из книги находим строку и возвращаем
        // на неё фокус (msg1220).
        tv.tag = b.url
        tv.setOnLongClickListener {
            vibrate(70)
            val batch = bookBatchActions(b)
            if (batch.isEmpty()) {
                downloadDefault(b)
            } else {
                val acts = ArrayList<Pair<String, () -> Unit>>()
                acts.add(getString(R.string.catalog_dl_action) to { vibrate(70); downloadDefault(b) })
                acts.addAll(batch)
                MaterialAlertDialogBuilder(act)
                    .setItems(acts.map { it.first }.toTypedArray()) { _, which -> acts[which].second() }
                    .show()
            }
            true
        }
        // msg7003: долгий тап скачивает книгу — тот же поступок доступен из меню
        // TalkBack, пункт «Действия», без удержания пальца. Те же пункты, что в
        // меню долгого (23.11.2026): книга + пачка автора/серии, если мы в ней.
        run {
            val acts = ArrayList<Pair<String, () -> Unit>>()
            acts.add(getString(R.string.catalog_dl_action) to {
                vibrate(70)
                downloadDefault(b)
            })
            acts.addAll(bookBatchActions(b))
            tv.setA11yActions(*acts.toTypedArray())
        }
    }

    /** Строка-элемент без роли «кнопки»: клик — основное действие. Возвращает
     *  TextView, чтобы вызывающий мог навесить долгое нажатие.
     *
     *  msg4173: снизу строки — линия-разделитель, вертикальные отступы 8dp → 11dp.
     *  Так строки списка (книги, папки, сами каталоги) не сливаются в одно полотно.
     *  Это просьба слабовидящего читателя из отзыва, поэтому и линия светлее обычных
     *  линий приложения, и воздух между строками больше прежнего. */
    private fun addRowText(
        label: String,
        cd: String? = null,
        onClick: () -> Unit,
    ): TextView {
        val tv = TextView(act).apply {
            text = label
            contentDescription = cd
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            setBackgroundResource(R.drawable.list_row_divider)
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }
        // У TextView нет роли «кнопка» — TalkBack просто прочитает текст (или cd).
        content().addView(tv, lp().apply { topMargin = dp(2); bottomMargin = dp(2) })
        return tv
    }

    // ---------------- Автодогрузка следующих страниц ----------------

    private fun setupAutoLoad() {
        val sv = binding.scroll
        sv.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            currentFeedSession()?.scrollY = scrollY
            val child = sv.getChildAt(0) ?: return@setOnScrollChangeListener
            if (sv.scrollY + sv.height >= child.height - dp(160)) maybeLoadMore()
        }
        sv.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                // Пока впереди есть страницы — TalkBack не должен говорить «конец списка».
                val s = currentFeedSession()
                if (s != null && s.loadedOnce && (s.nextUrl != null || s.loadingMore)) {
                    info.isScrollable = true
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val handled = super.performAccessibilityAction(host, action, args)
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && !host.canScrollVertically(1)) {
                    val s = currentFeedSession()
                    if (s != null && s.loadedOnce && (s.nextUrl != null || s.loadingMore)) {
                        maybeLoadMore()
                        return true
                    }
                }
                return handled
            }
        }
    }

    private fun maybeLoadMore(announce: Boolean = true) {
        val s = currentFeedSession() ?: return
        if (!s.loadedOnce || s.nextUrl == null || s.loadingMore) return
        if (s.failMsg != null) {
            // Догрузка уже сорвалась и кнопка «повторить» показана. Если человек
            // САМ дошёл свайпом до конца ещё раз — начинаем попытки заново, а не
            // заставляем его искать кнопку (09.10.2026). Служебная догрузка
            // короткой страницы с ошибкой не воюет.
            if (!announce) return
            Diag.log(act, "opds", "снова дошли до конца — пробую загрузить заново")
            s.failMsg = null
            s.retryCount = 0
            removePending()
        }
        loadNext(s, announce)
    }

    /** Если страница-первая короткая и каталог ещё не заполнил экран — догружаем
     *  вперёд, чтобы под самым концом не было пауз. Вслух об этом не говорим:
     *  это служебная догрузка, человек её не заказывал (жаловаться на тишину
     *  тут не на что). */
    private fun prefillIfShort(s: FeedSession) {
        val sv = binding.scroll
        val child = sv.getChildAt(0) ?: return
        if (child.height <= sv.height + dp(40) && s.nextUrl != null && s.failMsg == null) {
            maybeLoadMore(announce = false)
        }
    }

    /**
     * Догрузка следующей страницы. [announce] — сказать вслух «Догружаю следующие
     * книги…» (08.10.2026, просьба Сержа). Говорим только тогда, когда догрузку
     * заказал сам человек — дошёл свайпом до конца списка: до этого он ничего не
     * слышал и не понимал, почему дальше ничего не появляется. Служебная
     * догрузка короткой первой страницы ([prefillIfShort]) молчит.
     */
    private fun loadNext(s: FeedSession, announce: Boolean = true) {
        val url = s.nextUrl ?: return
        s.loadingMore = true
        removePending()
        val row = getString(R.string.catalog_more_loading)
        pendingRow = addHintRow(row)
        Diag.log(act, "opds", "догружаю страницу: $url (вслух: $announce)")
        if (announce) {
            binding.tvTitle.showStatus(row)
            Diag.log(act, "opds", "говорю вслух: «$row»")
        }
        Thread {
            val r = runCatching {
                val f = OpdsNet.get(act, url, acceptFeed)
                OpdsParser.parse(f.finalUrl, f.bytes)
            }
            runOnUiThread {
                s.loadingMore = false
                removePending()
                r.onSuccess { feed ->
                    s.retryCount = 0
                    s.failMsg = null
                    val known = s.items.mapNotNull { item ->
                        (item as? OpdsItem.Folder)?.url ?: (item as? OpdsItem.Book)?.url
                    }.toHashSet()
                    val fresh = feed.items.filter { item ->
                        val u = (item as? OpdsItem.Folder)?.url ?: (item as? OpdsItem.Book)?.url
                        u == null || !known.contains(u)
                    }
                    s.nextUrl = feed.nextUrl
                    if (feed.searchTemplate != null) s.searchTemplate = feed.searchTemplate
                    s.items.addAll(fresh)
                    appendLoaded(s, fresh)
                    Diag.log(act, "opds", "догружено: ${fresh.size}, дальше ${feed.nextUrl != null}")
                    if (s.nextUrl == null) {
                        val nf = s.items.count { it is OpdsItem.Folder }
                        val nb = s.items.count { it is OpdsItem.Book }
                        binding.tvTitle.showStatus(
                            getString(R.string.catalog_end, nf, nb),
                        )
                    } else {
                        binding.scroll.post { prefillIfShort(s) }
                    }
                }.onFailure { e ->
                    // Вход кончился посреди списка (#20) — спрашиваем и догружаем
                    // ту же страницу, строку «повторить» не показываем.
                    if (e is OpdsNeedLogin) {
                        Diag.log(act, "opds", "страница просит вход: $url")
                        askLogin(e.url, wrong = OpdsAuth.hasFor(act, e.url)) { loadNext(s) }
                        return@onFailure
                    }
                    // 0.4.83 (msg7001): в строку «повторить» идёт короткая причина
                    // по-русски; технический текст остаётся в журнале.
                    s.failMsg = netReason(act, e)
                    Diag.log(act, "opds", "страница не догрузилась: $url — ${e.message}")
                    // 09.10.2026, просьба Сержа: «НЕ ДОГРУЗИЛОСЬ: БИБЛИОТЕКА НЕ
                    // ОТВЕЧАЕТ. НАЖМИ, ЧТОБЫ ПОВТОРИТЬ — сделай, чтобы вместо
                    // этого сообщения автоматически обновлялась, чтобы я не жал
                    // кнопку». Поэтому вместо кнопки с первой же неудачи пробуем
                    // САМИ, с растущей паузой; кнопку показываем, только когда
                    // все попытки кончились.
                    scheduleRetry(s)
                }
            }
        }.start()
    }

    /**
     * Автоматический повтор неудачной догрузки (09.10.2026, просьба Сержа).
     *
     * Всего ТРИ попытки (первая неудача плюс два повтора): пауза 2 с, потом 5 с.
     * Больше не нужно — одна попытка у каталога занимает до 45 с (столько ждём
     * молчания сервера), так что длинный хвост повторов превращался в минуты с
     * висящей строкой «пробую ещё раз». Дойдя свайпом до конца списка ещё раз,
     * человек сам начинает попытки заново — отдельного «просто попробуй ещё»
     * счётчика не требуется.
     *
     * Пока попытки идут, в списке стоит тихая строка «Связь пропала — пробую ещё
     * раз…», и об этом говорится вслух — но не чаще раза в минуту
     * ([RETRY_SPEAK_EVERY_MS]): иначе при быстрых свайпах фраза звучала бы на
     * каждый заход.
     *
     * Кнопку «повторить» показываем ТОЛЬКО после последней неудачи — как
     * последнее средство, а не как единственный выход.
     */
    private fun scheduleRetry(s: FeedSession) {
        if (s.retryCount >= RETRY_MAX) {
            Diag.log(act, "opds", "автоповтор исчерпан (${s.retryCount}), показываю «повторить»")
            addRetryRow(s)
            return
        }
        s.retryCount++
        val wait = RETRY_DELAYS_MS[(s.retryCount - 1).coerceAtMost(RETRY_DELAYS_MS.size - 1)]
        if (s.retryCount == 1) {
            val now = SystemClock.elapsedRealtime()
            if (now - retrySpokenAt >= RETRY_SPEAK_EVERY_MS) {
                retrySpokenAt = now
                binding.tvTitle.showStatus(
                    getString(R.string.catalog_more_retrying_spoken),
                )
                Diag.log(act, "opds", "говорю вслух: связь пропала, пробую ещё раз")
            } else {
                Diag.log(act, "opds", "фразу про связь не повторяю: говорили меньше минуты назад")
            }
        }
        removePending()
        pendingRow = addHintRow(getString(R.string.catalog_more_retrying))
        Diag.log(act, "opds", "автоповтор ${s.retryCount}/$RETRY_MAX через $wait мс")
        binding.scroll.postDelayed({
            // Ленту могли закрыть или сменить, пока ждали.
            if (currentFeedSession() !== s) return@postDelayed
            removePending()
            s.failMsg = null
            loadNext(s, announce = false)
        }, wait)
    }

    /** Дописать пришедшую страницу в конец уже открытой ленты. */
    private fun appendLoaded(s: FeedSession, fresh: List<OpdsItem>) {
        val folders = fresh.filterIsInstance<OpdsItem.Folder>()
        val books = fresh.filterIsInstance<OpdsItem.Book>()
        if (folders.isNotEmpty()) {
            if (!s.foldersShown) {
                header(getString(R.string.catalog_sections))
                s.foldersShown = true
            }
            for (f in folders) addFolderRow(f)
        }
        if (books.isNotEmpty()) {
            if (!s.booksShown) {
                header(getString(R.string.catalog_books))
                s.booksShown = true
            }
            for (b in books) addBookRow(b)
        }
        maybeAnnounceBookHint(s)
        applyEnabled()
    }

    /**
     * Строка-состояние после того, как автоповтор не помог (09.10.2026).
     *
     * Была КНОПКА «Не догрузилось: … Нажми, чтобы повторить». Серж спросил:
     * «может, кнопка повторить вообще не надо?» — и по делу: повторять теперь
     * есть чем БЕЗ кнопки, достаточно свайпнуть до конца списка
     * ([maybeLoadMore] начинает попытки заново). Но совсем убирать строку
     * нельзя: тогда человек у конца списка не отличит «книги кончились» от
     * «сеть пропала» — он услышит только толчок о конце списка. Поэтому строка
     * осталась, но стала СООБЩЕНИЕМ, а не кнопкой: причина отказа плюс что
     * делать («листай дальше — попробую снова»). Нажатие тоже работает (для
     * зрячих и для тех, кто привык жать), но текст к нему не зовёт.
     */
    private fun addRetryRow(s: FeedSession) {
        val tv = TextView(act).apply {
            text = getString(R.string.catalog_more_state, s.failMsg.orEmpty())
            textSize = 15f
            setTextColor(Palette.DIM)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isFocusable = true
            isClickable = true
            setOnClickListener {
                // Ручное «попробовать» начинает счёт попыток заново: иначе первая
                // же неудача снова упёрлась бы в исчерпанный лимит.
                s.failMsg = null
                s.retryCount = 0
                loadNext(s)
            }
        }
        content().addView(tv, lp().apply { topMargin = dp(2); bottomMargin = dp(2) })
        pendingRow = tv
    }

    // ---------------- Страница книги ----------------

    private fun openBook(b: OpdsItem.Book, s: FeedSession?) {
        stashScroll()
        // Запомнить, с какой строки ушли, чтобы вернуться на неё после «Назад».
        s?.focusUrl = b.url
        nav.add(Nv.Book(b, s?.title ?: ""))
        renderTop()
    }

    /** [announce]=false — для молчаливой перерисовки после скачивания: страница
     *  та же, озвучка уже была (тост «Готово»). */
    private fun renderBookPage(cur: Nv.Book, announce: Boolean = true) {
        showSearch(false)
        binding.tvTitle.text = cur.item.title
        val v = content()
        v.removeAllViews()
        currentButtons.clear()
        removePending()
        // msg1264: на новой странице ссылка на кнопку прогресса сбрасывается —
        // заново ставится ниже, если страница показывает кнопку «Скачать».
        dlButton = null
        // 16.10.2026: строку процентов прошлой загрузки убираем вместе с кнопкой.
        dlProgressRow = null

        val b = cur.item
        val authorsLine = b.authors.filter { it.isNotBlank() }.joinToString(", ")
        val record = downloadedRecord(b)

        // Уже скачана — кнопка «Открыть в читалке» вместо «Скачать» (#41).
        if (record != null) {
            addButton(
                getString(R.string.catalog_book_open),
                getString(R.string.catalog_book_open_cd),
            ) {
                // msg1245: запись перечитываем в момент нажатия, а не в момент
                // отрисовки страницы. Страница после возврата из читалки НЕ
                // перерисовывается и держит запись с первого показа (до чтения,
                // глава 0) — повторный вход по ней прыгал бы в начало.
                val fresh = downloadedRecord(b)
                if (fresh != null) openInReader(fresh) else renderTop()
            }
        } else {
            // Большая кнопка скачивания (формат из настроек), на всю ширину — единственная
            // на странице (msg1996: маленький выбор формата убран, живёт в ⋮-меню окна).
            val dlKey = dlFmtKey()
            // msg4665: у книги ровно один формат — выбирать не из чего, берём его.
            // Иначе книга с одним PDF предлагала бы «Скачать FB2» и гнала в список.
            // 11.12.2026: если формат из настроек недоступен — пробовать другие
            // текстовые форматы по очереди (epub, txt, docx, fb2, pdf). Так книга
            // скачается автоматически даже когда автор раздал её разными файлами.
            // 14.12.2026: выбор формата переехал в общую дверь
            // [pickReadableFormat]. У неё нет «взять хоть что-нибудь»: mobi, rtf
            // и doc скачивались и потом не открывались («формат не
            // поддерживается»). Если читаемого формата нет — честно говорим об
            // этом вместо кнопки скачивания.
            val fmt = pickReadableFormat(b.downloads, ".$dlKey")
            val fmtLabel = fmt?.label ?: opdsFormatLabel(dlKey)
            if (b.downloads.isEmpty()) {
                addReadableText(getString(R.string.catalog_no_formats))
            } else if (fmt == null) {
                Diag.log(act, "opds",
                    "у книги «${b.title}» только нечитаемые форматы: ${unreadableFormatLabels(b.downloads)}")
                addReadableText(
                    getString(R.string.catalog_only_unreadable, unreadableFormatLabels(b.downloads))
                )
            } else {
                val primary = Button(act).apply {
                    text = getString(R.string.catalog_dl_with_fmt, fmtLabel)
                    // msg5161: форматов несколько — в озвучке называем формат.
                    // 0.4.83 (msg7003): про долгое нажатие больше не говорим —
                    // выбор форматов доступен и без удержания, именованным
                    // действием узла (ниже). Подсказка о жесте только удлиняла
                    // объявление кнопки.
                    contentDescription = getString(R.string.catalog_dl_primary_cd)
                    textSize = 17f
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setOnClickListener {
                        // Здесь fmt всегда НЕ null: ветку «читаемого формата нет»
                        // берёт на себя окно выше (1788), а прежняя проверка внутри
                        // стала мёртвым кодом после переезда выбора формата в
                        // pickReadableFormat (14.12.2026).
                        downloadFormat(b, fmt)
                    }
                    // msg5161: долгий тап — все форматы, какие есть у книги на
                    // сайте, чтобы выбрать руками. Короткий тап остаётся прежним
                    // (формат из настроек), поэтому жест ничего не ломает: кто
                    // привык скачивать в один тап, скачивает так же.
                    setOnLongClickListener {
                        vibrate(70)
                        showFormatDialog(b, getString(R.string.catalog_pick_fmt_dialog))
                        true
                    }
                    if (b.downloads.size > 1) {
                        // msg7003: тот же выбор форматов — в меню TalkBack, пункт «Действия».
                        setA11yActions(
                            getString(R.string.catalog_pick_format_action) to {
                                showFormatDialog(b, getString(R.string.catalog_pick_fmt_dialog))
                            }
                        )
                    }
                }
                content().addView(primary, lp().apply { topMargin = dp(2); bottomMargin = dp(2) })
                currentButtons.add(primary)
                // msg1264: запоминаем большую кнопку — на неё пойдёт живой прогресс.
                // Если книга уже качается (вошёл на страницу посреди загрузки) —
                // сразу показываем текущую подпись вместо «Скачать».
                dlButton = primary
                if (downloading && b.url == DownloadService.bookUrl) {
                    // Вошли на страницу посреди загрузки: кнопка называет ход
                    // одним словом, проценты — в отдельной строке (16.10.2026).
                    primary.text = dlButtonIdle()
                    primary.contentDescription = dlButtonIdle()
                    addDlProgressRow()
                }
            }
        }
        // msg1990/1993/1996: со страницы книги убраны маленькая кнопка выбора
        // формата и отдельная «Настройки скачивания» — Сергею на виду нужна одна
        // большая кнопка «Скачать», остальное живёт в ⋮-меню окна (там «Настройки
        // скачивания» уже есть, формат меняется внутри них). Формат по умолчанию
        // недоступен — большая кнопка сама покажет список доступных (#45).

        if (authorsLine.isNotEmpty()) {
            addReadableText(getString(R.string.catalog_info_authors, authorsLine))
        }
        val genresLine = b.genres.filter { it.isNotBlank() }.joinToString(", ")
        if (genresLine.isNotEmpty()) {
            addReadableText(getString(R.string.catalog_info_genres, genresLine))
        }
        if (cur.sourceTitle.isNotBlank()) {
            addReadableText(getString(R.string.catalog_info_source, cur.sourceTitle))
        }
        if (!b.annotation.isNullOrBlank() || !b.annotationHtml.isNullOrBlank()) {
            addAnnotation(b.annotationHtml, b.annotation)
        }
        addBottomLinks(b)
        applyEnabled()
        finishScrollTo(0)
        if (announce) {
            binding.tvTitle.showStatus(
                getString(R.string.catalog_book_announce, b.title, authorsLine),
            )
        }
    }

    /** Текстовый блок на странице книги: фокусируемый, чтобы TalkBack его читал. */
    private fun addReadableText(text: String) {
        content().addView(TextView(act).apply {
            this.text = text
            textSize = 16f
            setTextColor(Palette.INK)
            setLineSpacing(0f, 1.15f)
            isFocusable = true
            setPadding(dp(4), dp(4), dp(4), dp(10))
        }, lp())
    }

    /** Аннотация книги. Если каталог отдал HTML со ссылками — оставляем ссылки
     *  кликабельными: TalkBack выделяет их как отдельные элементы, двойной тап
     *  открывает браузер (#40). Без ссылок — обычный читаемый текст. */
    private fun addAnnotation(html: String?, plain: String?) {
        header(getString(R.string.catalog_annotation_title))
        val h = html?.takeIf { it.isNotBlank() }
        if (h != null) {
            val spanned = runCatching {
                Html.fromHtml(h, Html.FROM_HTML_MODE_LEGACY)
            }.getOrNull()
            if (spanned != null && spanned.isNotBlank()) {
                content().addView(TextView(act).apply {
                    text = spanned
                    textSize = 16f
                    setTextColor(Palette.INK)
                    setLineSpacing(0f, 1.2f)
                    movementMethod = LinkMovementMethod.getInstance()
                    isFocusable = true
                    setPadding(dp(4), dp(4), dp(4), dp(10))
                }, lp())
                return
            }
        }
        plain?.takeIf { it.isNotBlank() }?.let { addReadableText(it) }
    }

    /** Блок ссылок внизу страницы книги (#42): «Все книги автора», «Все книги
     *  серии», «Перейти на сайт». Первые две — разделы каталога, третья — браузер.
     *
     *  19.10.2026, просьба Сержа (смотрел карточку журнала): это СТРОКИ, а не
     *  кнопки — кнопочные плашки на карточке он попросил убрать, действия
     *  остались прежние. */
    private fun addBottomLinks(b: OpdsItem.Book) {
        // (подпись, касание = переход, долгое = меню пачки; у «сайта» длинного
        // нет). Пакет по долгому — 20.11.2026, просьба Сержа; с 23.11.2026 долгое
        // открывает МЕНЮШКУ («была менюшка и в ней скачать всю серию или всего
        // автора») — оба действия рядом, а не то одно, на котором держал.
        val links = ArrayList<Triple<String, () -> Unit, (() -> Unit)?>>()
        b.authorFeed?.let { r ->
            val label = r.label.ifBlank { getString(R.string.catalog_author_link) }
            // Вид ленты записан ЯВНО: с 23.11.2026 долгое на строке книги ВНУТРИ
            // этой ленты предлагает «Скачать все книги автора» без угадывания.
            batchKinds[r.url] = "author"
            links.add(Triple(label, {
                nav.add(Nv.Feed(r.url, label))
                renderTop()
            }, { batchRowMenu(b) }))
        }
        b.seriesFeed?.let { r ->
            val label = r.label.ifBlank { getString(R.string.catalog_series_link) }
            batchKinds[r.url] = "series"
            links.add(Triple(label, {
                nav.add(Nv.Feed(r.url, label))
                renderTop()
            }, { batchRowMenu(b) }))
        }
        b.siteUrl?.takeIf { it.isNotBlank() }?.let { url ->
            links.add(Triple(getString(R.string.catalog_site_link), { openBrowser(url) }, null))
        }
        if (links.isEmpty()) return
        header(getString(R.string.catalog_links_title))
        for ((label, onClick, onLong) in links) {
            val tv = addActionText(label, onClick)
            if (onLong != null) {
                tv.setOnLongClickListener { vibrate(50); onLong(); true }
                // То же — в меню TalkBack «Действия»: слепому долгоe удержание
                // доступнее давать кнопкой доступа, а не жестом (msg7003).
                tv.setA11yActions(
                    getString(R.string.catalog_batch_row_action) to { vibrate(50); onLong() },
                )
            }
        }
    }

    /** Долгое на строке «Все книги автора/серии» (23.11.2026, просьба Сержа:
     *  «при долгом нажатии на серию была менюшка и в ней — скачать всю серию
     *  или всего автора»). Оба действия на одном экране: раньше долгое запускало
     *  ровно то, на чём держал, и чтобы взять «другое», надо было сначала
     *  отменять это. Пункт сам знает состояние: пачка этой ленты качается —
     *  «отменить», ждёт в очереди — «убрать из очереди», иначе — «скачать». */
    private fun batchRowMenu(b: OpdsItem.Book) {
        val acts = ArrayList<Pair<String, () -> Unit>>()
        b.seriesFeed?.let { r ->
            addBatchAction(
                acts,
                r.url,
                r.label.ifBlank { getString(R.string.catalog_series_link) },
                "series",
                getString(R.string.catalog_batch_all_series),
            )
        }
        b.authorFeed?.let { r ->
            addBatchAction(
                acts,
                r.url,
                b.author ?: r.label.ifBlank { getString(R.string.catalog_author_link) },
                "author",
                getString(R.string.catalog_batch_all_author),
            )
        }
        if (acts.isEmpty()) return
        MaterialAlertDialogBuilder(act)
            .setItems(acts.map { it.first }.toTypedArray()) { _, which -> acts[which].second() }
            .show()  // msg1977: без «Закрыть» — меню гасит системный «назад»
    }

    /** Один пункт пачки, знающий своё состояние: эта же лента качается —
     *  «отменить», ждёт в очереди — «убрать из очереди», иначе — «скачать…».
     *  Общая дорога для меню страницы книги и долгого на книге в списке
     *  (23.11.2026) — формулировки и поведение обязаны совпадать. */
    private fun addBatchAction(
        acts: ArrayList<Pair<String, () -> Unit>>,
        url: String,
        fallback: String,
        kind: String,
        startLabel: String,
    ) {
        when {
            DownloadService.batchUrl == url -> acts.add(
                getString(R.string.catalog_batch_cancel_row) to { batchToggle(url, fallback, kind) },
            )
            DownloadService.isQueued(url) -> acts.add(
                getString(R.string.catalog_batch_drop_row) to { batchToggle(url, fallback, kind) },
            )
            else -> acts.add(startLabel to { batchToggle(url, fallback, kind) })
        }
    }

    /** Вид ленты по её заголовку, когда вход не был по ссылке страницы книги:
     *  Coollib подписывает «Книги автора X», флибуста — «Автор: X»,
     *  серии — «Произведения серии „X“» / «Серия: X». Перепутать опасно
     *  (папка «Автор» против «Автор\Серия»), поэтому только явные подписи;
     *  не угадали — в меню просто не будет пункта пачки либо возьмёмся за
     *  related-ссылку самой книги (она точнее любого заголовка). */
    private fun guessBatchKind(title: String): String? {
        val t = title.lowercase()
        return when {
            t.contains("книги автора") || t.contains("все книги автора") || t.startsWith("автор:") -> "author"
            t.contains("книги серии") || t.contains("книги в серии") || t.contains("в серии") ||
                t.contains("все книги серии") ||
                t.contains("произведения серии") || t.startsWith("серия:") -> "series"
            else -> null
        }
    }

    /** Действия пачки для долгого на СТРОКЕ КНИГИ в списке (23.11.2026, просьба
     *  Сержа: «стою на авторе, долгий тап — и в менюшке скачать все книги
     *  автора; то же на серии — скачать всю серию, и папка „Автор\Серия“»).
     *  Контекст берём от текущей ленты: вид записан при входе со страницы
     *  книги, у подлент наследуется, иначе угадан по заголовку; если вида
     *  нет — related-ссылки самой книги (автор/серия), если каталог их даёт.
     *  Адрес тот же, что качает меню страницы книги: дедуп и очередь — общие. */
    private fun bookBatchActions(b: OpdsItem.Book): List<Pair<String, () -> Unit>> {
        val acts = ArrayList<Pair<String, () -> Unit>>()
        val s = currentFeedSession()
        val kind = s?.let { batchKinds[it.url] ?: guessBatchKind(it.title) }
        if (s != null && kind != null) {
            addBatchAction(
                acts, s.url, s.title, kind,
                getString(
                    if (kind == "series") R.string.catalog_batch_all_series
                    else R.string.catalog_batch_all_author,
                ),
            )
        } else {
            b.seriesFeed?.let { r ->
                addBatchAction(
                    acts, r.url, r.label.ifBlank { getString(R.string.catalog_series_link) },
                    "series", getString(R.string.catalog_batch_all_series),
                )
            }
            b.authorFeed?.let { r ->
                addBatchAction(
                    acts, r.url, b.author ?: r.label.ifBlank { getString(R.string.catalog_author_link) },
                    "author", getString(R.string.catalog_batch_all_author),
                )
            }
        }
        return acts
    }

    /** Долгое на строке «Все книги автора/серии» и пункт «⋮» на списке: запустить
     *  пачку, а если эта же пачка уже качается — отменить, если ждёт в очереди —
     *  убрать из неё (Серж: «кнопка отмена либо в шторке, либо долгим удержанию
     *  там же», и 23.11.2026: «несколько серий подряд — все в очередь»).
     *  Переспроса нет: служба соберёт список, скажет число и начнёт; итог —
     *  тостом и карточкой. */
    private fun batchToggle(feedUrl: String, fallbackName: String, kind: String) {
        if (DownloadService.batchUrl == feedUrl) {
            DownloadService.cancelNow(act)
            toast(getString(R.string.catalog_batch_cancelling))
            return
        }
        if (DownloadService.dropQueued(feedUrl)) {
            toast(getString(R.string.catalog_batch_unqueued))
            return
        }
        lastBatchFeed = feedUrl
        lastBatchName = fallbackName
        lastBatchKind = kind
        // Сколько пачек впереди: текущая (если служба занята) плюс ожидающие.
        val ahead = (if (DownloadService.running) 1 else 0) + DownloadService.queuedBatches
        DownloadService.startBatch(act, feedUrl, DownloadStore.safeName(fallbackName), kind)
        if (ahead > 0) {
            toast(act.qtyPlural(R.plurals.catalog_batch_queued, ahead))
        }
    }

    /** Строка-действие на карточке книги: обычный текст, как «Год издания» и
     *  «Формат» выше, но нажимается. Роли «кнопка» у TextView нет — диктор
     *  читает сам текст и говорит про двойное нажатие. */
    private fun addActionText(label: String, onClick: () -> Unit): TextView {
        val tv = TextView(act).apply {
            this.text = label
            textSize = 16f
            setTextColor(Palette.INK)
            setLineSpacing(0f, 1.15f)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }
        content().addView(tv, lp())
        return tv
    }

    private fun openBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: Exception) {
            toast(getString(R.string.catalog_link_fail, url))
        }
    }

    // ---------------- Панель поиска (msg3214) ----------------

    /** msg3214: вместо диалога по центру — панель под шапкой, как в читалке.
     *  Показывается кнопкой 🔍 шапки, когда верхняя лента поисковая. */
    private fun searchPanelOpen(): Boolean =
        binding.searchPanel.isVisible

    /** Открыть панель поиска. focusField — сразу поставить фокус в поле и поднять
     *  клавиатуру (обычный вход по 🔍); false — панель без клавиатуры. */
    private fun openSearchPanel(focusField: Boolean) {
        binding.searchPanel.visibility = View.VISIBLE
        if (focusField) {
            binding.etSearch.requestFocus()
            showSoftKeyboard()

        }
    }

    private fun closeSearchPanel() {
        binding.searchPanel.visibility = View.GONE
        hideKeyboard()
    }

    /** 🔍 в шапке: открыть ОКНО поиска (06.12.2026, просьба Сержа — «как в
     *  Google, поле поверх окошка»). Панель с полем больше не открывается: она
     *  существовала ради набора слова, а теперь слово вводят в окне. */
    private fun toggleSearchPanel() {
        val s = currentFeedSession()?.takeIf { it.searchTemplate != null } ?: return
        binding.etSearch.setText("")
        openSearchSheet(s)
    }

    /** Окно ввода слова для поиска по каталогу. */
    private fun openSearchSheet(s: FeedSession) {
        SearchSheet(
            act,
            SearchHistory.CATALOG,
            hint = getString(R.string.catalog_search_hint),
            onSearch = { q -> searchWith(s, q) },
            onVoice = { startVoiceSearch(s) },
        ).show()
    }

    /** Поиск словом из окна: обычный проход по шаблону ленты. */
    private fun searchWith(s: FeedSession, q: String) {
        binding.etSearch.setText(q)
        runSearch(s, q)
    }

    private fun showSoftKeyboard() {
        val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(binding.etSearch, 0)
    }

    private fun hideKeyboard() {
        val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    /** «Найти» по тексту из поля. Пусто — подсказка, поиск не начинаем. */
    private fun searchFromField() {
        val s = currentFeedSession()?.takeIf { it.searchTemplate != null } ?: return
        val q = binding.etSearch.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) {
            binding.etSearch.showStatus(getString(R.string.catalog_search_empty))
            binding.etSearch.requestFocus()
            return
        }
        runSearch(s, q)
    }

    /** Прогнать запрос [q] по шаблону поиска ленты [s] — общий путь для
     *  панели поиска и голосового ввода. Панель перед переходом прячем. */
    private fun runSearch(s: FeedSession, q: String) {
        val template = s.searchTemplate ?: return
        // 06.12.2026: удачный запрос (и из поля, и из голосового ввода) попадает
        // в историю поиска — по ней поле потом подсказывает.
        SearchHistory.remember(act, SearchHistory.CATALOG, q)
        closeSearchPanel()
        val url = template.replace("{searchTerms}", URLEncoder.encode(q, "UTF-8"))
        stashScroll()
        nav.add(Nv.Feed(url, getString(R.string.catalog_search) + ": " + q))
        renderTop()
    }

    /** Голосовой поиск (msg1421, переделан msg4755): слушаем микрофон САМИ.
     *
     *  Раньше звали системное окно распознавания (ACTION_RECOGNIZE_SPEECH) —
     *  оно поднималось ~2 с, всё это время Jieshuo читал его подсказку, а
     *  владелец начинал говорить сразу и терял начало фразы. По diag.log
     *  22:52 в каталог уходили огрызки одной фразы: «сталь», «и сталь»,
     *  «пламя из стали» — 1,8–2,0 с на попытку против 12,8 с у удачной.
     *  Плюс на возврате окна фокус терялся, и каталог перечитывался — отсюда
     *  «куча всего говорит».
     *
     *  Теперь: микрофон наш, окно никуда не уходит — перечитывать после возврата
     *  нечего, подсказку никто не читает. О готовности сообщает сам
     *  распознаватель: свой [SoundFx.listen] убран (msg6404), иначе звучало два
     *  сигнала подряд — системный и наш.
     *  Читалку (MainActivity) не трогаем — там прежний путь работает (msg4755).
     *
     *  Перед распознаванием тихо ставим фоновое чтение на паузу и убираем
     *  клавиатуру: TTS и стук клавиш в микрофоне испортили бы распознавание. */
    private fun startVoiceSearch(s: FeedSession) {
        MediaSessionService.pause()
        hideKeyboard()
        // msg6175: любой вход в голосовой поиск начинается с тишины — диктор
        // не должен говорить в открытый микрофон (кнопка 🎤, долгое нажатие 🔍).
        A11y.hush(act)
        // Своего распознавателя на устройстве нет — остаётся системное окно.
        if (!SpeechRecognizer.isRecognitionAvailable(act)) {
            startDialogRecognition(s)
            return
        }
        if (act.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startOwnRecognition(s)
            return
        }
        // Разрешения нет — просим один раз. Отказали — системное окно: оно
        // работает в своём процессе и нашего разрешения не требует.
        Diag.log(act, "voice", "прошу разрешение на микрофон")
        act.requestPermission(Manifest.permission.RECORD_AUDIO) { granted ->
            Diag.log(act, "voice", if (granted) "микрофон разрешён" else "микрофон запрещён")
            if (granted) startOwnRecognition(s) else startDialogRecognition(s)
        }
    }

    /** Свой распознаватель (msg4755): микрофон внутри приложения.
     *
     *  msg6308: открываем микрофон сразу, без ожидания тишины. Ожидание
     *  (msg6288) задумывалось против речи диктора, но держало микрофон до 3,5 с:
     *  поток доступности числится активным и когда диктор молчит, так что
     *  владелец ждал сигнала несколько секунд. Молчание кнопок даёт не оно, а
     *  [A11y.muteLongClickAnnouncement] — она и осталась. */
    private fun startOwnRecognition(s: FeedSession) {
        endRecognition()
        voiceFinished = false
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(act) }.getOrNull()
        if (r == null) {
            startDialogRecognition(s)
            return
        }
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                // Микрофон реально слушает — только теперь зовём говорить.
                // msg6175: диктор мог начать озвучку уже после нажатия — гасим
                // ещё раз, чтобы его голос не попал в открытый микрофон.
                A11y.hush(act)
                // Своего сигнала здесь нет намеренно (msg6404): распознаватель
                // подаёт свой, и два подряд звучали как сбой.
                // 0.4.83 (msg7005): зато есть толчок — на беззвучном телефоне
                // системного сигнала не слышно, и начало фразы угадывалось.
                Vibra.confirm(act)
                Diag.log(act, "voice", "микрофон слушает")
            }

            override fun onBeginningOfSpeech() {
                Diag.log(act, "voice", "речь пошла")
            }

            override fun onEndOfSpeech() {}

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onRmsChanged(rmsdB: Float) {}

            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onResults(results: Bundle?) {
                if (voiceFinished) return
                val q = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.takeIf { it.isNotBlank() }
                endRecognition()
                Diag.log(act, "voice", if (q == null) "пусто" else "услышал: $q")
                if (q == null) {
                    binding.root.showStatus(getString(R.string.search_voice_retry))
                    return
                }
                // Введённой фразы владелец не видит — озвучиваем, что ищем.
                binding.root.showStatus(
                    getString(R.string.catalog_search_voice_announce, q)
                )
                runSearch(s, q)
            }

            override fun onError(error: Int) {
                if (voiceFinished) return
                endRecognition()
                Diag.log(act, "voice", "распознавание не вышло, код $error")
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    // Разрешение отобрали на ходу — старый путь ещё работает.
                    startDialogRecognition(s)
                    return
                }
                binding.root.showStatus(getString(R.string.search_voice_retry))
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            // Язык — системный: владелец говорит на языке телефона.
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Не обрывать фразу на первой паузе: название книги диктуют
            // вразбивку, между словами человек дышит. Движки смотрят на эти
            // подсказки по-разному, но без них результат приходил огрызком.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1500L
            )
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        runCatching { r.startListening(intent) }.onFailure {
            Diag.log(act, "voice", "старт распознавания упал: ${it.message}")
            endRecognition()
            startDialogRecognition(s)
        }
    }

    /** Погасить свой распознаватель (новое нажатие, уход из окна, «назад»).
     *  Флаг [voiceFinished] глушит запоздалые колбэки — cancel() дёргает
     *  onError. destroy() следом сгоряча не зовём: часть движков на это
     *  ругается, поэтому даём распознавателю договорить с движком. */
    private fun endRecognition() {
        voiceFinished = true
        val r = recognizer ?: return
        recognizer = null
        runCatching { r.cancel() }
        if (::binding.isInitialized) {
            binding.root.postDelayed({ runCatching { r.destroy() } }, 300)
        }
    }

    /** Прежний путь (msg1421): системное окно распознавания. Он же — запасной,
     *  когда своего распознавателя нет или не дали микрофон. */
    private fun startDialogRecognition(s: FeedSession) {
        endRecognition()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.catalog_search_voice_prompt))
        }
        try {
            act.launchForResult(intent) { r -> handleVoiceResult(r) }
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.search_voice_unavailable))
        }
    }

    // ---------------- Общие блоки контента ----------------

    private fun header(text: String) {
        content().addView(TextView(act).apply {
            this.text = text
            textSize = 19f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Palette.ACCENT)
            setPadding(dp(4), dp(16), dp(4), dp(4))
        })
    }

    /** Текст-подсказка экрана. Возвращаем вью: на неё переносим диктора, когда
     *  лента пришла пустой, — иначе человек слышит сводку и остаётся в тишине. */
    private fun hint(text: String): TextView {
        val tv = TextView(act).apply {
            this.text = text
            textSize = 15f
            setTextColor(Palette.DIM)
            setPadding(dp(4), dp(2), dp(4), dp(10))
            isFocusable = true
        }
        content().addView(tv, lp())
        hintRow = tv
        return tv
    }

    private fun addHintRow(text: String): TextView = TextView(act).apply {
        this.text = text
        textSize = 15f
        setTextColor(Palette.DIM)
        setPadding(dp(4), dp(10), dp(4), dp(10))
        // Строки «Догружаю следующие книги…» и «повторить» человек должен уметь
        // добраться свайпом, а не только увидеть глазами (08.10.2026).
        isFocusable = true
    }.also { content().addView(it, lp()) }

    private fun addButton(label: String, cd: String? = null, onClick: () -> Unit): Button {
        val b = Button(act).apply {
            text = label
            contentDescription = cd
            textSize = 17f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }
        content().addView(b, lp().apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })
        currentButtons.add(b)
        return b
    }

    // ---------------- Диалоги управления каталогами ----------------

    private fun showAddDialog() {
        val input = EditText(act).apply {
            hint = getString(R.string.catalog_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(input)
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.catalog_url_dialog)
            .setView(box)
            .setPositiveButton(R.string.catalog_add_ok) { _, _ ->
                var url = input.text?.toString()?.trim().orEmpty()
                if (url.isEmpty()) return@setPositiveButton
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://$url"
                }
                if (url == "https://" || !url.contains(".") || url.startsWith("https://.")) {
                    toast(getString(R.string.catalog_bad_url))
                    return@setPositiveButton
                }
                val name = OpdsPrefs.hostOf(url)
                OpdsPrefs.add(act, name, url)
                toast(getString(R.string.catalog_added, name))
                renderTop()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    // ---------------- Настройки скачивания (кнопка ⚙) ----------------

    /** Осталась одна ручка — формат. Раньше тут был ещё выбор «папки
     *  скачивания»; с 20.11.2026 скачивание идёт в папку книг (Серж: «давай
     *  объединим наши папки… пускай всё в одну папку качается, в нашу для
     *  книг»), отдельной папки скачивания в настройках больше нет. */
    private fun openDlSettings() {
        dlDialog?.dismiss()
        openDlFormatDialog()
    }

    /** «Куда качать» больше не спрашиваем — окно только про формат. */
    private fun openDlFormatDialog() {
        dlDialog = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.dl_format_title)
            .setSingleChoiceItems(
                OPDS_READABLE_FORMATS.map { it.second }.toTypedArray(),
                OPDS_READABLE_FORMATS.indexOfFirst { it.first == dlFmtKey() }.coerceAtLeast(0),
            ) { d, which ->
                prefs.edit {
                    putString(
                        OpdsPrefs.KEY_DL_FMT,
                        OPDS_READABLE_FORMATS[which].first,
                    )
                }
                d.dismiss()
                // На странице книги большая кнопка показывает формат — обновляем её.
                val cur = nav.lastOrNull()
                if (cur is Nv.Book) renderBookPage(cur, announce = false)
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    // ---------------- Скачивание книги ----------------

    /** Формат по умолчанию из настроек ("fb2"/"epub"/"txt"/"pdf"). */
    private fun dlFmtKey(): String {
        val key = prefs.getString(OpdsPrefs.KEY_DL_FMT, OpdsPrefs.DEFAULT_DL_FMT)
            ?: OpdsPrefs.DEFAULT_DL_FMT
        return key.lowercase().takeIf { k -> OPDS_READABLE_FORMATS.any { it.first == k } }
            ?: OpdsPrefs.DEFAULT_DL_FMT
    }

    /** Куда качать: папка КНИГ (20.11.2026 — объединение, отдельной папки
     *  скачивания нет). null = во внутреннюю папку приложения. */
    private fun dlTree(): String? = prefs.getString(LibraryActivity.KEY_TREE, null)

    /** Скачанные из каталога записи: лежат во внутренней папке или в выбранной. */
    private fun downloadedRecords(): List<BookRecord> {
        val dir = Uri.fromFile(File(filesDir, "books")).toString()
        val tree = dlTree()
        // Куда могла лечь скачанная книга (0.3.48): внутренняя папка приложения,
        // SAF-tree, document-пространство дерева или реальный путь папки через
        // All-files (MixPlorer не умеет createDocument — файл пишется File-путем).
        // Без реального пути кнопка «Скачать» не менялась бы на «Открыть» (msg1224).
        val prefixes = ArrayList<String>()
        prefixes.add(dir)
        if (tree != null) {
            prefixes.add(tree + "/document/")
            prefixes.add(tree.replaceFirst("/tree/", "/document/"))
            if (AllFiles.granted(act)) {
                AllFiles.resolveDir(act, tree.toUri())?.let { d ->
                    prefixes.add(Uri.fromFile(d).toString() + "/")
                }
            }
        }
        return BookStore.all(act).filter { rec ->
            prefixes.any { rec.uri.startsWith(it) }
        }
    }

    /** Скачана ли уже эта книга (для кнопки «Открыть в читалке» #41).
     *  msg1333/1336: раньше искали по названию+автору среди записей папки
     *  скачивания. Но при первом открытии в читалке MainActivity переписывает
     *  запись файловыми названием/автором (registerOpen) — и карточка после
     *  возврата переставала узнавать скачанное: кнопка снова звала «Скачать»,
     *  а повторное скачивание плодило копии «… (1)». Теперь первым делом ищем
     *  по прямой ссылке sourceUrl (её запись не теряет) по всей библиотеке —
     *  кнопка остаётся «Открыть в читалке» после любого открытия книги. */
    /** Удалить скачанную книгу прямо со страницы книги в каталоге
     *  (06.12.2026, просьба Сержа: «скачал, открыл, посмотрел, не понравилась —
     *  надо удалить, и чтобы из библиотеки тоже»). Раньше для этого приходилось
     *  уходить на полку. Ядро то же, что у полки ([BookDelete.book]): сначала
     *  файл, и только если он стёрт — запись; файл стереть не вышло — книгу не
     *  трогаем и говорим об этом словами. */
    private fun confirmDeleteDownloaded(rec: BookRecord) {
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.book_delete_title)
            .setMessage(getString(R.string.book_delete_msg, rec.displayTitle))
            .setPositiveButton(R.string.book_delete_yes) { _, _ ->
                val o = BookDelete.book(act, rec, withFiles = true)
                Diag.log(
                    act, "opds",
                    "удаление скачанной книги «${rec.displayTitle}»: " +
                        if (o.removed) "книга и файл удалены" else "не вышло — книга осталась на полке",
                )
                if (o.removed) {
                    Vibra.confirm(act)
                    toast(getString(R.string.book_deleted))
                    // Страница перерисуется: книга больше не «скачана», и на её
                    // месте снова большая кнопка «Скачать».
                    renderTop()
                } else {
                    Vibra.error(act)
                    toast(getString(R.string.book_delete_file_stays))
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show()
    }

    private fun downloadedRecord(b: OpdsItem.Book): BookRecord? {
        // Все адреса скачивания книги из ленты: запись каталога хранит тот из
        // них, по которому реально качали (sourceUrl, ставится при скачивании
        // #100). Совпадение по ссылке не зависит от переписанных названия/автора.
        val feedUrls = ArrayList<String>()
        if (b.url.isNotBlank()) feedUrls.add(b.url)
        b.downloads.forEach { if (it.url.isNotBlank()) feedUrls.add(it.url) }
        val bySource = BookStore.all(act).firstOrNull { rec ->
            rec.sourceUrl != null && feedUrls.contains(rec.sourceUrl)
        }
        if (bySource != null) return bySource
        // Запасной путь для записей без sourceUrl (докачано до #100): название
        // и автор по папке скачивания, как раньше.
        return downloadedRecords().firstOrNull { rec ->
            rec.title != null && rec.title == b.title &&
                (b.author == null || rec.author == null || rec.author == b.author)
        }
    }

    /** Долгое нажатие на строку списка: если книга скачана — открываем, иначе
     *  скачиваем формат по умолчанию (вибрацию уже сделал вызывающий). */
    private fun downloadDefault(b: OpdsItem.Book) {
        val rec = downloadedRecord(b)
        if (rec != null) {
            toast(getString(R.string.catalog_open_existing, b.title))
            openInReader(rec)
            return
        }
        val key = dlFmtKey()
        // msg4665: единственный формат книги берём как есть, без выбора.
        val fmt = b.downloads.firstOrNull { it.ext == ".$key" } ?: b.downloads.singleOrNull()
        if (fmt != null) {
            downloadFormat(b, fmt)
        } else {
            val avail = b.downloads.map { it.label }.joinToString(", ")
            toast(getString(R.string.catalog_no_fmt, opdsFormatLabel(key), avail))
            showFormatDialog(b, getString(R.string.catalog_pick_fmt_dialog))
        }
    }

    private fun showFormatDialog(b: OpdsItem.Book, title: String?) {
        val list = b.downloads
        if (list.isEmpty()) {
            toast(getString(R.string.catalog_no_formats))
            return
        }
        val dlg = MaterialAlertDialogBuilder(act)
            .setTitle(title ?: getString(R.string.catalog_fmt_dialog))
            .setItems(list.map { it.label }.toTypedArray()) { _, which ->
                vibrate(50)
                downloadFormat(b, list[which])
            }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
    }

    /** Начать скачивание книги (0.4.83, msg7004).
     *
     *  Работу делает служба [DownloadService]: загрузка не умирает вместе с
     *  окном, о ходе говорит тихое уведомление с полосой и кнопкой «Отменить»,
     *  а вслух звучат только начало и конец. Окно лишь подписывает кнопку
     *  процентами, пока оно открыто. */
    private fun downloadFormat(b: OpdsItem.Book, fmt: OpdsFormat) {
        if (DownloadService.running) {
            toast(getString(R.string.catalog_dl_busy))
            return
        }
        val rec = downloadedRecord(b)
        if (rec != null) {
            toast(getString(R.string.catalog_already, b.title))
            openInReader(rec)
            return
        }
        // Запомнили попытку: если библиотека попросит вход, повторим её же.
        lastDlBook = b
        lastDlFmt = fmt
        applyEnabled()
        // msg1264: подпись «Скачивание…» сразу, не дожидаясь первого байта.
        // 16.10.2026: без числа — проценты идут в строку под кнопкой, которую
        // диктор не читает (просьба Сержа).
        val curNow = nav.lastOrNull()
        if (curNow is Nv.Book && curNow.item.url == b.url) {
            dlButton?.let { btn ->
                btn.text = dlButtonIdle()
                btn.contentDescription = dlButtonIdle()
            }
            addDlProgressRow()
        }
        DownloadService.start(act, b, fmt)
    }

    /** Открыть уже скачанную книгу в читалке (как из библиотеки). */
    private fun openInReader(rec: BookRecord) {
        if (rec.status == BookRecord.STATUS_NEW) {
            BookStore.upsert(act, rec.copy(
                status = BookRecord.STATUS_READING,
                lastOpenedAt = System.currentTimeMillis(),
            ))
        }
        val i = Intent(act, MainActivity::class.java)
        i.putExtra(MainActivity.EXTRA_URI, rec.uri)
        i.putExtra(MainActivity.EXTRA_CHAPTER, rec.chapter)
        i.putExtra(MainActivity.EXTRA_SENTENCE, rec.sentence)
        // «Назад» из книги вернёт сюда, на этот экран каталога (#52).
        i.putExtra(MainActivity.EXTRA_FROM_CATALOG, true)
        startActivity(i)
    }

    /** Короткая вибрация — подтверждение долгого нажатия / выбора формата. */
    private fun vibrate(ms: Long) = Vibra.selection(act, ms)
}

/** msg2445: запомнить последнее место в каталоге — чтобы повторный вход с полки
 *  (кнопка «Каталоги», ⋮ полки) открывал то же место, где ты был, а не корень
 *  «Мои каталоги». Храним ленту-стек (url + заголовок по порядку) и, если стояли
 *  на странице книги, саму книгу с подписью источника. Живёт в памяти процесса:
 *  перезапуск приложения начинает каталог с корня, что и ожидаемо. */
object CatalogMemory {
    var feeds = ArrayList<Pair<String, String>>()
    var topBook: OpdsItem.Book? = null
    var topBookSource = ""

    // На диск место НЕ пишем (msg4266): Сергей решил, что история ходит только
    // внутри текущего сеанса, а холодный запуск открывает каталог с корня.
}
