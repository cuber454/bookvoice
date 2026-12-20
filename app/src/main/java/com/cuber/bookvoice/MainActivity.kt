package com.cuber.bookvoice

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.Voice
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cuber.bookvoice.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isVisible

class MainActivity : AppCompatActivity(), ReaderEngine.Host {

    private lateinit var binding: ActivityMainBinding

    /** Плеер живёт в движке (#38). Окно и экран настроек берут его через этот
     *  геттер — голос/скорость меняются на живой книге сразу. */
    internal val player: SpeechPlayer
        get() = ReaderEngine.player
            ?: throw IllegalStateException("ReaderEngine не подключён (attach в onCreate)")

    private lateinit var layoutManager: LinearLayoutManager

    // Состояние чтения живёт в движке (ReaderEngine, #38 шаг 1) — окно только
    // читает/пишет его через эти обёртки. Пока окно открыто, движок подключён
    // (attach в onCreate), поэтому обёртки всегда валидны.
    private var book: BookDocument?
        get() = ReaderEngine.book
        set(v) { ReaderEngine.book = v }
    private var chapterIdx: Int
        get() = ReaderEngine.chapterIdx
        set(v) { ReaderEngine.chapterIdx = v }
    private var sentenceIdx: Int
        get() = ReaderEngine.sentenceIdx
        set(v) { ReaderEngine.sentenceIdx = v }
    private var playing: Boolean
        get() = ReaderEngine.playing
        set(v) { ReaderEngine.playing = v }

    /** Книга, для которой уже собрана лента списка (портянка, msg4308).
     *  Состояние ОКНА, а не движка: смена книги — пересобрать ленту, смена
     *  главы внутри той же книги — только перевести каретку. */
    private var adapterBook: BookDocument? = null

    // Прогресс по всей книге — для слайдера перемотки и оценки времени чтения.
    // chapterStart[c] — номер первого предложения главы c в глобальной нумерации,
    // cumWords[i] — сколько слов в предложениях с номерами < i.
    private var chapterStart: IntArray
        get() = ReaderEngine.chapterStart
        set(v) { ReaderEngine.chapterStart = v }
    private var cumWords: LongArray
        get() = ReaderEngine.cumWords
        set(v) { ReaderEngine.cumWords = v }
    private var scrubbing = false
    /** msg4673: последний процент, проговорённый во время драга по бегунку, и
     *  время той проговаривки — чтобы не повторяться и не забивать очередь речи. */
    private var lastScrubPct = -1
    private var lastScrubAt = 0L
    /** 30.10.2026 (просьба Сержа: «на ползунке — „прочитано 19%“, а когда меняю —
     *  только число, без мусорного текста»). Пока человек КРУТИТ ползунок
     *  (пальцем или свайпом диктора), значение озвучиваем коротко; как только он
     *  остановился или снова встал на ползунок — возвращаем полную подпись
     *  «прочитано N%». */
    private var sliderAdjusting = false
    private val sliderAdjustReset = Runnable {
        sliderAdjusting = false
    }

    /** 30.10.2026: подпись ползунка собирается НА ЛЕТУ — в тот момент, когда
     *  диктор спрашивает состояние вида. Раньше мы писали её в
     *  `stateDescription` из [syncSlider], и каждая запись была для диктора
     *  событием: Серж крутил ползунок («Перемотка книги 24»), отпускал, ничего
     *  больше не делал — и через полторы секунды слышал второй раз «Перемотка
     *  книги прочитано 24». Теперь вида никто не трогает: пока крутят — «24%»,
     *  потом — «прочитано 24%», и звучит это только когда диктор сам спросит. */
    private fun installSliderState() {
        binding.seekProgress.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (Build.VERSION.SDK_INT >= 30) {
                    val pct = readPercent()
                    info.stateDescription = if (sliderAdjusting) "$pct%" else "прочитано $pct%"
                }
            }
        }
    }
    /** Портянка (msg4330): пока применяем место с прокрутки, сами список не
     *  прокручиваем — рука уже там, а лишний scrollToPosition дёрнул бы ленту
     *  (и снёс бы с экрана заголовок главы, на котором остановился читатель). */
    private var suppressScroll = false
    /** Портянка (msg4372): куда читатель увёл ленту рукой. Держим отдельно от
     *  «верхней строки на остановке»: между «увёл» и «отпустил» лента успевает
     *  дёрнуться назад за голосом (авто-прокрутка к читаемому), и к остановке
     *  цель потерялась бы. Ставится, когда читаемое предложение уехало с экрана;
     *  снимается на остановке прокрутки (там её и разбирает [applyScrollPlace]). */
    private var pendingScrollTarget: Pair<Int, Int>? = null
    /** msg6416: строка, к которой лента едет НАШИМ заказом (переход по главе,
     *  оглавление, закладка, автопрокрутка за голосом), и срок этой поездки.
     *  −1 — ничего не заказано. Нужно, чтобы отличать свою прокрутку от
     *  читательской: раньше на переходе мы двигали ленту к новому месту, тут же
     *  срабатывал [noteScrollTarget], видел, что читаемое ещё не на экране, и
     *  записывал в «цель руки» ВЕРХНЮЮ строку — ту, где лента стояла ДО перехода.
     *  Через 300 мс [applyScrollPlace] эту цель применяла и возвращала место
     *  назад, к прежней главе. Читатель листал вперёд — книга уезжала назад. */
    private var scrollRequestRow = -1
    private var scrollRequestUntil = 0L

    /** Касание, в котором лента поехала под пальцем (downTime), и такое же
     *  касание предыдущего раза. По ним видно, ОДНО это касание с листанием или
     *  читатель уже отпустил ленту и делает новый жест: только первое считаем
     *  листанием. */
    private var scrollDragDown = 0L
    private var lastScrollDragDown = 0L

    /** Касание, которое сейчас обрабатывает слушатель жестов (downTime). */
    private var gestureDown = 0L

    /** Щипок по тексту (30.10.2026, просьба тестера): распознаватель заводит
     *  [installPinch], а кормит его слушатель касаний ленты — тот же, что
     *  разбирает свайпы. */
    private lateinit var fontPinch: ScaleGestureDetector

    /** В этом касании был щипок: свайпом его не считаем, иначе раздвигание
     *  пальцев заодно перелистывало главу. */
    private var pinchedInGesture = false

    /** Когда последний раз говорили размер шрифта по ходу щипка. */
    private var lastFontAnnounceAt = 0L
    /** Последний процент, показанный на экране чтения (msg4377) — чтобы не
     *  писать в журнал одну и ту же строку на каждое обновление статистики. */
    private var lastLoggedPct = -1
    private var voiceName: String?
        get() = ReaderEngine.voiceName
        set(v) { ReaderEngine.voiceName = v }

    // #102: свой голос/скорость книги — зеркало полей BookRecord открытой книги
    // (движок тоже держит их для применения при открытии).
    private var perBookEngine: String?
        get() = ReaderEngine.perBookEngine
        set(v) { ReaderEngine.perBookEngine = v }
    private var perBookVoice: String?
        get() = ReaderEngine.perBookVoice
        set(v) { ReaderEngine.perBookVoice = v }
    private var perBookSpeed: Float?
        get() = ReaderEngine.perBookSpeed
        set(v) { ReaderEngine.perBookSpeed = v }
    private var voiceMissingAnnounced: Boolean
        get() = ReaderEngine.voiceMissingAnnounced
        set(v) { ReaderEngine.voiceMissingAnnounced = v }

    // #101: история явных переходов для «Вернуться на предыдущее место».
    // Тип Place объявлен в ReaderEngine.kt — общий с движком.
    private val backStack = java.util.ArrayDeque<Place>()

    // #105/#106: выделение фрагмента. selAnchor — начало (первое удержание);
    // второе удержание открывает окно действий. rangeEnd — конец куска при
    // «Прочитать выделенное»: движок проверяет его в автопродолжении.
    private var selAnchor: Place? = null
    private var rangeEnd: Place?
        get() = ReaderEngine.rangeEnd
        set(v) { ReaderEngine.rangeEnd = v }

    // msg1137/1139: восстановленное место и флаги навигации — в движке
    // (guardResetToStart читает их и при чтении без окна).
    private var restoredPlace: Place?
        get() = ReaderEngine.restoredPlace
        set(v) { ReaderEngine.restoredPlace = v }
    private var userMoved: Boolean
        get() = ReaderEngine.userMoved
        set(v) { ReaderEngine.userMoved = v }
    private var openingWindow: Boolean
        get() = ReaderEngine.openingWindow
        set(v) { ReaderEngine.openingWindow = v }
    // msg1725: название книги попало в шапку ещё ДО разбора файла (из записи) —
    // заголовок уже объявлен при показе окна, дублирующая озвучка по готовности
    // не нужна.
    private var headerAnnouncedAtOpen = false

    /** 29.10.2026: висит вопрос о языке книги. Пока он висит, своё название книги
     *  вслух НЕ говорим — оно перебивало вопрос (жалоба Сержа: «предупреждение не
     *  успевает проговориться»). Скажем после ответа ([startAfterLangAsk]). */
    private var langAskPending = false

    /** Название книги, отложенное на время вопроса о языке (см. [langAskPending]). */
    private var titleAfterLangAsk: String? = null

    /** Пауза между названием книги и началом чтения после ответа про язык: диктор
     *  должен договорить название, прежде чем заговорит синтезатор, иначе одну
     *  речь обрывает другая. */
    private val TITLE_BEFORE_READING_MS = 2_200L
    // msg1736/1739: «BookVoice» при открытии — это имя окна (Activity label),
    // объявляемое в момент появления. Перенос фокуса на tvHeader Jieshuo роняет
    // (лог 0.3.77), инъекция текста в window-state через делегат события не
    // приходят (лог 0.3.78). Лечим источник: window title окна (setTitle) =
    // название книги, ставим ДО показа окна — при появлении объявится книга.

    private val handler = Handler(Looper.getMainLooper())

    /** Пробелы подряд — одним регулярным выражением на всё окно (30.09.2026):
     *  [sentenceTextAt] теперь зовут и при показе узла диктору, а там компиляция
     *  выражения на каждый вызов — лишняя работа. */
    private val wsRun = Regex("\\s+")

    // Состояние поиска по книге. Совпадения храним по всей книге (глава,
    // предложение), searchCurrent — номер текущего совпадения в этом списке.
    private var searchMatches: List<Pair<Int, Int>> = emptyList()
    private var searchCurrent = -1
    private var searchGen = 0
    // 12.11.2026 (жалоба «нажимаю „Далее“, а ничего не делает»): проход по книге
    // идёт в фоне, и кнопки обязаны говорить, ЧТО происходит, а не молчать.
    // searchRunning — поиск ещё идёт; searchQuery — что искали (пусто = ещё не
    // искали, это разные случаи для объяснения).
    private var searchRunning = false
    private var searchQuery = ""

    // Свой распознаватель речи (msg6270, перенос из каталога): микрофон внутри
    // приложения вместо системного окна. voiceFinished глушит запоздалые
    // колбэки погашенного распознавателя.
    private var voiceRecognizer: SpeechRecognizer? = null
    private var voiceFinished = false

    /** Разрешение на микрофон. Спросили — своё распознавание, отказали — системное
     *  окно: оно работает в своём процессе и нашего разрешения не требует. */
    private val askMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Diag.log(this, "voice", if (granted) "микрофон разрешён" else "микрофон запрещён")
        if (granted) startOwnRecognition() else startDialogRecognition()
    }

    /** Системное окно распознавания речи (прежний путь и запасной). 30.09.2026:
    *  старый `startActivityForResult` устарел, ответ приходит сюда. */
    private val askVoiceRecognition = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        applyVoiceWord(
            data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.takeIf { it.isNotBlank() }
        )
    }

    // msg4308: список — вся книга одной лентой. Позиция в ленте (row) — не то же
    // самое, что предложение в главе, поэтому на входе переводим её обратно в
    // «главу + предложение» (placeOf), а в движок уже уходит привычное место.
    // msg6322: строка ленты — абзац, а не предложение. Нажатия приходят уже
    // разобранными до места в книге: предложение внутри абзаца знает сам текст
    // (ParagraphView), адаптеру остаётся прибавить номер первого предложения.
    private val adapter = SentenceAdapter(
        onSentenceClick = { ch, s -> onSentenceTapped(ch, s) },
        onSentenceLongClick = { ch, s -> onSentenceLongPressed(ch, s) },
        onSentenceDict = { ch, s -> openDictForSentence(ch, s) },
        onSentenceDrop = { ch, s -> dropSimilarLines(ch, s) },
        onSentenceReply = { ch, s -> makeReplyFromSentence(ch, s) },
        onSentenceUndrop = { ch, s -> undropSimilarLines(ch, s) },
        canUndrop = { ch, s -> canUndropLine(ch, s) },
        onSentenceShow = { ch, s -> showSentenceForA11y(ch, s) },
    )

    private val prefs by lazy { getSharedPreferences("reader", MODE_PRIVATE) }

    /** Команды с гарнитуры/TalkBack, пришедшие из [MediaSessionService].
     *  Диагностические тосты и вибрация убраны (0.3.14): кнопки уже доходят
     *  до нас, озвучивать каждое нажатие не нужно. */
    // #38: окно — экран движка. Что движок решает нарисовать (текущее
    // предложение, смена главы, кнопка play/pause, тост, озвучка) — приходит
    // сюда через [ReaderEngine.Host]. Медиа-команды с гарнитуры идут движку
    // напрямую (MediaSessionService.listener ставит attach), окну они не нужны.

    override fun onShowCurrent() = showCurrent()

    /** Явный переход: глава, оглавление, закладка, поиск, откат при старте.
     *  В такое время лента обязана поехать к новому месту, а прежняя цель руки
     *  ([pendingScrollTarget]) устаревает — она про место, от которого мы ушли.
     *  Без этого выходило так (журнал Сергея 24.09.2026, «Человек и мир.
     *  2 класс»): чтение стоит, читатель листал книгу рукой — цель руки осталась
     *  висеть; следующий свайп по главам двигал место, но лента к нему не ехала
     *  ([scrollToSentence] упирался в чужую цель), а на остановке прокрутки
     *  лента записывала место ПО СЕБЕ и возвращала книгу в начало (в журнале:
     *  «цель с ленты: глава 0, предл. 0», «место записано в книгу: глава 0,
     *  предл. 0 (0%)»). На слух это «свайпаю по главам — не читает и не
     *  двигается», а место в книге при этом терялось. */
    private var jumping = false

    override fun onChapterLoaded() {
        jumping = true
        try {
            pendingScrollTarget = null
            loadChapter()
        } finally {
            jumping = false
        }
    }

    override fun onPlayStateChanged() {
        updatePlayButton()
        // Портянка (msg4338): чтение встало, а лента стоит не на читаемом —
        // читатель уехал рукой и смотрит в другое место; оно и становится
        // местом книги, с него продолжит ▶. Читаемое на экране (обычная пауза,
        // конец главы) — трогать нечего. Ключ «Прокручивать экран за чтением»
        // выключен — лента за голосом не ходит, брать её верх нельзя.
        // 24.10.2026: галочек про прокрутку больше нет — прокрутка всегда идёт за
        // чтением, и место чтения всегда переходит туда, куда прокрутил человек
        // (решение Сержа: «прокрутка за чтением, место по прокрутке — всегда»).
        if (!playing) {
            // msg6416: проверяем ещё раз на самом деле, а не «в момент паузы».
            // goTo останавливает плеер, чтобы перезапустить чтение с нового места:
            // пауза длится мгновение, и через 300 мс голос уже звучит снова. Тогда
            // эта отложенная проверка попадала в ветку «читатель увёл ленту ПРИ
            // чтении» и место прыгало по чужой цели.
            binding.sentenceList.postDelayed({
                if (!playing) applyScrollPlace()
            }, 300)
        }
    }

    override fun onMovedInChapter(s: Int) {
        jumping = true
        try {
            // Тот же явный переход, только внутри главы (см. [jumping]).
            pendingScrollTarget = null
            adapter.setCurrent(chapterIdx, s)
            scrollToSentence(chapterIdx, s)
            updatePosition()
        } finally {
            jumping = false
        }
    }

    override fun onToast(msg: String) = toast(msg)

    override fun onAnnounce(text: String) {
        binding.sentenceList.showStatus(text)
    }

    override fun onSpeedUiRefresh() {
        refreshSpeedValue()
        updateStats()
    }

    // ——— «Книга дочитана — удалить?» (07.10.2026, просьба Сержа) ———

    /** Вопрос уже показан (или показывается) — второй раз не поднимаем. */
    private var endAskShowing = false

    /** Движок дочитал книгу до конца. Показываем вопрос только когда окно
     *  читалки на экране и в фокусе: с погашенным экраном (чтение живёт и без
     *  окна) диктор всё равно ничего не прочитает. Ответа нет — вопрос остаётся
     *  у движка ([ReaderEngine.endAskRecord]) и всплывёт, когда владелец вернётся
     *  в читалку: [onWindowFocusChanged] спросит снова. */
    override fun onBookEndAsk() = maybeShowEndAsk()

    private fun maybeShowEndAsk() {
        if (endAskShowing || isFinishing || isDestroyed) return
        if (!hasWindowFocus()) return
        val rec = ReaderEngine.endAskRecord() ?: return
        endAskShowing = true
        // 16.12.2026 (просьба Сержа): в конце книги из серии предлагать следующую —
        // иначе группы серий на полке ради чего-то, а читать по одной книге вслепую
        // долго. Окно остаётся ОДНИМ вопросом: либо две кнопки, как раньше, либо три,
        // когда следующая книга серии реально лежит на полке.
        val next = nextSeriesBook(rec)
        if (next != null) {
            Diag.log(
                this, "lib",
                "книга дочитана: спрашиваю про удаление и предлагаю следующую «${next.name}»",
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.book_end_ask_title)
                .setMessage(
                    getString(
                        R.string.book_end_next_msg,
                        rec.displayTitle,
                        Series.nameOf(rec, seriesRoot()) ?: "",
                        next.displayTitle,
                    )
                )
                .setPositiveButton(R.string.book_end_next_read) { _, _ ->
                    ReaderEngine.endAskDone()
                    openNextSeriesBook(next)
                }
                .setNeutralButton(R.string.book_end_next_delete) { _, _ ->
                    deleteFinishedBookAndNext(rec, next)
                }
                .setNegativeButton(R.string.book_end_keep) { _, _ -> ReaderEngine.endAskDone() }
                .setOnCancelListener { ReaderEngine.endAskDone() }
                .setOnDismissListener { endAskShowing = false }
                .show()
            return
        }
        Diag.log(this, "lib", "книга дочитана: спрашиваю про удаление «${rec.name}»")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.book_end_ask_title)
            .setMessage(getString(R.string.book_end_ask_msg, rec.displayTitle))
            .setPositiveButton(R.string.book_delete_yes) { _, _ -> deleteFinishedBook(rec) }
            .setNegativeButton(R.string.book_end_keep) { _, _ -> ReaderEngine.endAskDone() }
            .setOnCancelListener { ReaderEngine.endAskDone() }
            .setOnDismissListener { endAskShowing = false }
            .show()
    }

    /** Корень папки книг — нужен, чтобы имя серии из пути совпало с тем, что
     *  считает полка (`LibraryActivity.booksRootForGroups`). */
    private fun seriesRoot(): String? = runCatching {
        prefs.getString(LibraryActivity.KEY_TREE, null)?.let {
            it.toUri().lastPathSegment?.split('/')?.lastOrNull()
        }
    }.getOrNull()

    /** Следующая книга той же серии: ближайший больший номер на полке, файл жив.
     *  Несколько условий молча отключают предложение, и все они честные:
     *  - настройка выключена;
     *  - стоит таймер сна — человек договорился остановиться, и continuing читать
     *    вторую книгу после «до конца главы» значит перебить его решение;
     *  - у этой книги номер неизвестен: тогда мы не знаем, что «следующая», и
     *    выдумывать порядок договорились нельзя (см. правило в AGENTS.md). */
    private fun nextSeriesBook(rec: BookRecord): BookRecord? {
        if (!prefs.getBoolean(KEY_NEXT_SERIES, true)) return null
        if (ReaderEngine.sleepTimerActive) return null
        val root = seriesRoot()
        // Те же ключи групп, что строит полка (со слиянием книг без автора): иначе
        // читалка станет искать следующую книгу в другой группе, чем показывает
        // заголовок на полке (17.12.2026).
        val keys = ShelfGroups.groupKeys(BookStore.all(this), root)
        val key = keys[rec] ?: return null
        val mine = Series.orderKey(Series.numberOf(rec))
        if (mine == Double.MAX_VALUE) return null
        return BookStore.all(this)
            .filter { it.uri != rec.uri && keys[it] == key }
            .map { it to Series.orderKey(Series.numberOf(it)) }
            .filter { it.second > mine }
            .minByOrNull { it.second }
            ?.first
            ?.takeIf { BookStore.openable(this, it.uri) }
    }

    /** Открыть следующую книгу так же, как это делает тап по строке полки: новая
     *  читалка поверх, это окно закрываем, чтобы назад вело на полку, а не в
     *  дочитанную книгу. */
    private fun openNextSeriesBook(next: BookRecord) {
        Diag.log(this, "lib", "дочитана: открываю следующую из серии «${next.name}»")
        Vibra.confirm(this)
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_URI, next.uri)
        )
        finish()
    }

    /** «Удалить и читать следующую»: сначала удаление (нельзя бросить книгу на
     *  полке, если решили убрать), потом открытие следующей. */
    private fun deleteFinishedBookAndNext(rec: BookRecord, next: BookRecord) {
        ReaderEngine.endAskDone()
        val o = BookDelete.book(this, rec, withFiles = true)
        Diag.log(
            this, "lib",
            "дочитана с удалением ${rec.name}: " + when {
                !o.removed -> "файл стереть не удалось — книга осталась на полке"
                o.fileGone -> "книга и файл удалены"
                else -> "книга убрана с полки, файл остался"
            }
        )
        if (!o.removed) {
            Vibra.error(this)
            toast(getString(R.string.book_delete_file_stays))
            return
        }
        openNextSeriesBook(next)
    }

    /** «Удалить» в вопросе о дочитанной книге: стираем файл и убираем запись с
     *  полки (то же ядро, что у удаления с полки, — [BookDelete]), после чего
     *  читалка закрывается: читать больше нечего. Файл стереть не вышло — книгу
     *  не трогаем и говорим правду (12.10.2026, решение Сержа). */
    private fun deleteFinishedBook(rec: BookRecord) {
        ReaderEngine.endAskDone()
        val o = BookDelete.book(this, rec, withFiles = true)
        Diag.log(
            this, "lib",
            "дочитанная книга ${rec.name}: " + when {
                !o.removed -> "файл стереть не удалось — книга осталась на полке"
                o.fileGone -> "книга и файл удалены"
                else -> "книга убрана с полки, файл остался"
            }
        )
        if (o.removed) {
            Vibra.confirm(this)
            toast(getString(R.string.book_deleted))
        } else {
            Vibra.error(this)
            toast(getString(R.string.book_delete_file_stays))
        }
        // Книга дочитана: гасим чтение и уходим на полку — и когда запись убрана,
        // и когда файл стереть не вышло (книга там же, строкой).
        ReaderEngine.close()
        startLibrary()
    }

    private var currentUri: String?
        get() = ReaderEngine.currentUri
        set(v) { ReaderEngine.currentUri = v }

    // 12.12.2026: обложка в режиме «без текста». Кэшируем ответ по адресу
    // книги: второй раз файл не открываем, а при смене книги начинаем заново.
    private var coverUri: String? = null
    private var coverBitmap: Bitmap? = null
    private var currentName: String?
        get() = ReaderEngine.currentName
        set(v) {
            ReaderEngine.currentName = v
            // Имя книги помним и в настройках (29.09.2026): словарю оно нужно,
            // чтобы предложить «правило только для этой книги» даже после того,
            // как процесс читалки закрылся (сам ReaderEngine имя не хранит).
            prefs.edit { putString(KEY_LAST_BOOK_NAME, v) }
        }

    /** Почему последняя книга не открылась, словами — для журнала (28.09.2026).
     *  Раньше и «файл не прочитан», и «разбор упал» давали одну фразу про формат,
     *  и по логу нельзя было понять, что случилось: проверка показала, что две
     *  книги из чужого проводника не открывались обе, а причин могло быть две
     *  разных. */
    private var lastOpenWhy: String? = null

    /** Чем кончилась попытка прочитать файл (исключение провайдера). */
    private var lastReadError: String? = null

    // Аудиофокус (#98/#99), состояние звонков и наушников целиком переехали в
    // движок (ReaderEngine): там живут haveAudioFocus, pausedByFocusLoss,
    // audioFocusListener, noisyReceiver и их регистрация.

    // 30.10.2026: attachBaseContext с TextScale убран — размер текста больше не
    // поднимает всё окно. Книга берёт своё число из [BookFont] (шрифт только
    // текста книги), а окна продолжают слушаться системного размера шрифта.

    override fun onCreate(savedInstanceState: Bundle?) {
        // msg5730: тема окна (обычная или контрастная) — до создания разметки.
        Palette.applyTo(this)
        super.onCreate(savedInstanceState)
        Diag.header(this)
        // 06.10.2026: включён ли опытный режим (секретный раздел настроек, см.
        // [ExpertPrefs]) — пишем сразу после шапки. Иначе при разборе жалобы не
        // понять, почему у человека читалка ведёт себя не как у всех: ручки
        // скрытые, и вопросами это не выяснить.
        if (ExpertPrefs.isOn(this)) {
            Diag.log(
                this, "app",
                "экспериментальные настройки: включены (заготовок впрок ${ExpertPrefs.prefetch(this)})"
            )
        }
        // 30.09.2026: чем закончился прошлый запуск — сразу в журнал, не дожидаясь
        // окна «Не засыпать». Причина от системы плюс наша отметка «читали» — это
        // и есть ответ на «читал, и встало», причём даже тогда, когда журнал
        // присылают, в окно не заходя (см. SleepGuard.lastExit).
        SleepGuard.lastExit(this)?.let { e ->
            Diag.log(
                this, "power",
                "прошлый запуск: ${e.reason}; чтение шло=${KeepAwake.wasReadingAtLastExit(this)}",
            )
        }
        // msg6338: кого обслуживаем — TalkBack или Jieshuo — видно в diag.log.
        A11y.logReaders(this)
        // Живой инстанс ридера: экран настроек достаёт через него плеер,
        // чтобы скорость/голос менялись сразу, без перезапуска книги.
        active = this
        binding = ActivityMainBinding.inflate(layoutInflater)
        binding.tvHeader.markAccessibilityHeading()
        ViewCompat.setScreenReaderFocusable(binding.tvHeaderAuthor, true)
        binding.tvVoiceTitle.markAccessibilityHeading()
        setContentView(binding.root)
        // SDK 36: окно edge-to-edge — прижимаем корень к безопасной зоне, иначе
        // шапка читалки уедет под статус-бар, нижние кнопки — под жестовую зону.
        edgeToEdge(binding.root)

        // msg6260 → msg6278 → msg6300. Шум «12 из 340» убираем, но осторожно:
        // снимаем только счёт строк, а ленте метку списка оставляем — без неё
        // TalkBack перестаёт прокручивать текст свайпами (проверено на 0.4.46,
        // см. NoItemCountLayoutManager). Сергей: «поставь в эту партию, если что
        // потом откатим». Откат — одна строка: LinearLayoutManager(this).
        layoutManager = NoItemCountLayoutManager(this)
        binding.sentenceList.layoutManager = layoutManager
        binding.sentenceList.adapter = adapter
        binding.sentenceList.setHasFixedSize(true)
        // 30.10.2026: текст листается СТРАНИЦАМИ — и пальцем, и свайпом диктора
        // (см. [PageList]). Высоту страницы спрашиваем в момент переворота, а
        // после переворота переносим место книги на верхнюю строку.
        binding.sentenceList.pageHeight = { pageHeightPx() }
        binding.sentenceList.onFlipped = { dir -> onPageFlipped(dir) }
        // Наблюдение за фокусом диктора (29.09.2026, жалоба «фокус улетает на
        // кнопку Ещё или Читать»): пишем, кто получает доступностный фокус.
        // Поведение не меняем — только журнал; по нему видно, уходит ли диктор из
        // текста на кнопку и в какой момент.
        A11y.watchFocus(binding.root, "читалка") { ribbonState() }
        // Портянка (msg4330): лента теперь одна на всю книгу, и рука уезжает по
        // ней дальше, чем уезжала по одной главе. Остановился — верхняя строка
        // экрана становится местом книги: слайдер, «Глава N из M» и процент едут
        // за ней, и это место книга запоминает. Пока голос читает — не
        // вмешиваемся, иначе чтение дёргается под пальцем.
        binding.sentenceList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0) return
                noteScrollTarget()
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                // 09.10.2026: помним ТОЛЬКО руку — состояние DRAGGING значит, что
                // ленту сейчас тянет палец. Пометка «лента ехала» нужна ровно
                // затем, чтобы не принять за выбор места касание или свайп,
                // пришедшее в ТОМ ЖЕ касании, что и листание. Ставить её и на
                // SETTLING нельзя: лента доезжает сама и после наших переходов, и
                // тогда настоящий свайп по главам отбрасывался бы (жалоба Сержа
                // «свайпами не ходит вправо-влево по главам» — у всех его свайпов
                // в журнале стояло «после прокрутки=true (20-50 мс)»).
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    lastScrollDragDown = scrollDragDown
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    scrollDragDown = 0L
                    applyScrollPlace()
                    // 29.10.2026: лента доехала — подсветку ставим заново. За время
                    // прокрутки строка могла быть перерисована без подсветки
                    // (жалоба «читает дальше, а подсветка не переключается»);
                    // одна лишняя перерисовка абзаца это лечит.
                    adapter.setCurrent(chapterIdx, sentenceIdx)
                }
            }
        })

        installSwipe()
        installPinch()
        // 30.10.2026: цвет нижних кнопок — из настроек (по умолчанию как в теме).
        applyButtonColors()

        // msg2403/2415: «Голос чтения» в нижнем ряду и «Свернуть» в шторке.
        // Открытая шторка держит нижние кнопки видимыми — скорость слышна на лету.
        binding.btnVoice.setOnClickListener { toggleVoicePanel() }
        binding.btnVoiceClose.setOnClickListener { hideVoicePanel() }
        binding.btnToc.setOnClickListener { showTocDialog() }
        // 08.12.2026, просьба Сержа: имя книги и строка места — кнопки в окно
        // «Книга и место» (автор, глава целиком, счётчики, время). Оба вида и
        // без того в обходе; clickable сам говорит диктору «двойной тап —
        // открыть», отдельной подсказки не просит.
        binding.tvHeader.setOnClickListener { showBookInfo() }
        // 08.12.2026, вечер (решение Сержа «только оглавление»): тап по СТРОКЕ
        // Места открывает оглавление — смысл строки «где я», а оглавление и
        // так встаёт на текущую главу с пометкой «сейчас». Статистика
        // осталась за названием книги.
        binding.tvPosition.setOnClickListener { showTocDialog() }
        // 11.12.2026 (режим «как аудиокнига»): в нём вместо ленты предложений
        // видна одна строка. Касание — пауза/продолжить, долгое нажатие —
        // вернуть текст книги (и обратно настройкой).
        // Той же датой, вечер: строка говорит ОДНО слово — что сделает касание
        // («Пауза» / «Читать»), как кнопка внизу. Место, процент и остаток
        // здесь больше не повторяются: они в строке над ползунком, а длинная
        // фраза из трёх фактов и двух подсказок превращалась в шум.
        binding.hiddenStatus.setOnClickListener { togglePlay() }
        binding.hiddenStatus.setOnLongClickListener {
            prefs.edit { putBoolean(KEY_UI_TEXT, true) }
            applyReaderUi()
            updatePosition()
            toast(getString(R.string.hidden_text_back))
            true
        }
        // Долгое нажатие НЕ описываем словами в самой строке: подпись уходит в
        // действие доступности «вернуть текст книги», диктор назовёт его только
        // тому, кто ищет действия. Класс кнопки — чтобы TalkBack сказал
        // «кнопка», а не «текст».
        binding.hiddenStatus.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_LONG_CLICK,
                        getString(R.string.hidden_restore_text),
                    ),
                )
            }
        }
        // Поиск по книге: короткое нажатие — панель (поле, микрофон,
        // Назад/Далее/Закрыть); долгое — сразу голосовой ввод слова.
        // 12.11.2026, решение Сержа: кнопки «Найти» в панели больше нет — её
        // работу делает «Далее»: нет результатов — ищет, есть — шагает вперёд.
        binding.btnSearch.setOnClickListener { onSearchButtonTap() }
        binding.btnSearch.setOnLongClickListener {
            onSearchLongPress()
            true
        }
        // msg6288: framework после долгого нажатия рассылает LONG_CLICKED, и
        // диктор объявляет кнопку второй раз — уже поверх открытого микрофона.
        A11y.muteLongClickAnnouncement(binding.btnSearch)
        binding.btnSearchMic.setOnClickListener { startVoiceSearch() }
        binding.btnSearchPrev.setOnClickListener { stepSearch(-1) }
        binding.btnSearchNext.setOnClickListener { stepSearch(+1) }
        binding.btnSearchClose.setOnClickListener { closeSearchPanel() }
        binding.etSearch.setOnEditorActionListener { _, _, _ ->
            searchFromField()
            true
        }
        // Закладка: короткое нажатие — список закладок книги (переход к месту,
        // удаление — там же, справа у каждой строки); долгое — сразу создать
        // закладку на текущем месте без диалога (если уже есть — подсказка).
        binding.btnBookmark.setOnClickListener { onBookmarkClick() }
        binding.btnBookmark.setOnLongClickListener {
            onBookmarkLongClick()
            true
        }
        // #101: «⋮ Ещё» — действия читалки (вернуться на прежнее место).
        binding.btnMore.setOnClickListener { showMoreDialog() }
        binding.btnPlayPause.setOnClickListener { togglePlay() }
        // msg2695/2699: долгое нажатие «▶» — действие из настройки play_long.
        // Возвращаем true всегда (съедаем событие): даже в режиме «Выключено»
        // долгое нажатие не должно случайно запустить чтение.
        binding.btnPlayPause.setOnLongClickListener {
            onPlayPauseLongClick()
            true
        }
        // Тем же способом у кнопки «▶»: слов о долгом нажатии диктор не говорит,
        // действие (таймер сна) остаётся и в меню «Действия».
        if (prefs.getString(KEY_PLAY_LONG, PLAY_LONG_SLEEP) != PLAY_LONG_OFF) {
            A11y.replaceLongPress(binding.btnPlayPause, getString(R.string.play_long_sleep)) {
                onPlayPauseLongClick()
            }
        }
        // msg5220/msg5266: у каждой из четырёх кнопок читалки два действия из
        // общей палитры — короткое и долгое; оба назначаются в «Управлении»,
        // диспетчер тот же, что у свайпов. Долгое подтверждаем вибрацией: списка
        // на нём больше нет, и без толчка незрячему не за что зацепиться — сработал
        // ли вообще долгий тап. Действие «Выключено» молчит: обещать толчком
        // нечего.
        val buttonViews: List<Pair<ReaderButton, android.view.View>> = listOf(
            READER_BUTTONS[0] to binding.btnPrevChapter,
            READER_BUTTONS[1] to binding.btnNextChapter,
            READER_BUTTONS[2] to binding.btnPrevSentence,
            READER_BUTTONS[3] to binding.btnNextSentence,
        )
        for ((b, view) in buttonViews) {
            view.setOnClickListener { runGestureAction(readerButtonAction(prefs, b)) }
            view.setOnLongClickListener {
                val long = readerButtonLongAction(prefs, b)
                if (long != G_NONE) {
                    Vibra.confirm(this)
                    runGestureAction(long)
                }
                true
            }
            // 28.09.2026 (просьба Сержа): диктор больше не объявляет «долгое
            // нажатие» на этих кнопках — о срабатывании говорит вибрация. Само
            // действие остаётся и доступно из меню «Действия» диктора.
            val longAct = readerButtonLongAction(prefs, b)
            if (longAct != G_NONE) {
                A11y.replaceLongPress(
                    view,
                    gestureActionLabel(this, prefs, longAct),
                ) {
                    Vibra.confirm(this)
                    runGestureAction(longAct)
                }
            }
        }
        // Кнопки скорости (#58): шаг по списку скорости, меняют темп на лету.
        binding.btnSpeedDown.setOnClickListener { nudgeSpeed(up = false) }
        binding.btnSpeedUp.setOnClickListener { nudgeSpeed(up = true) }
        // msg3081+: кнопки-ячейки панели быстрого доступа. Клик — переключиться
        // на книгу ячейки; долгий клик — закрепить/снять закрепление книги.
        installQuickPanelHandlers()
        // msg2375: кнопка «Отметить дочитанной» с экрана убрана — действие живёт в
        // ⋮-меню читалки (showMoreDialog).

        // Слайдер перемотки по всей книге: тянем — едем по предложениям,
        // отпустили — перепрыгиваем к выбранному месту.
        binding.seekProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                // 30.10.2026: пока ползунок крутят, значение звучит коротко —
                // только число (см. [sliderAdjusting]). Взводим здесь, потому что
                // свайпы диктора приходят именно сюда (fromUser = true).
                if (fromUser && sb != null) {
                    sliderAdjusting = true
                    sb.removeCallbacks(sliderAdjustReset)
                    sb.postDelayed(sliderAdjustReset, SLIDER_ADJUST_MS)
                }
                // Свайпы TalkBack меняют значение ползунка БЕЗ onStart/onStopTrackingTouch,
                // поэтому раньше позиция книги не применялась вовсе: бегунок уезжал,
                // а чтение стартовало со старого места. Прыгаем сразу, как только
                // значение на слайдере разошлось с текущей позицией. Реальный
                // пальцевой драг по-прежнему обрабатываем на отпускании (scrubbing).
                if (scrubbing) {
                    // msg4673: пока палец на бегунке, syncSlider молчит (позицию
                    // книги применяем на отпускании) — и о движении ползунок не
                    // сообщал ничего: Сергей слышал процент только после
                    // отпускания. Проговариваем процент сами, по ходу.
                    if (fromUser) announceScrubPercent(progress)
                    return
                }
                if (progress != currentGlobal()) jumpToGlobal(progress, announce = false)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                scrubbing = true
                // msg4673: новый драг — проговариваем с первого же процента.
                lastScrubPct = -1
                lastScrubAt = 0L
                // Пока крутим слайдер, чтение не должно мешать — ставим паузу,
                // но аудиофокус держим, чтобы вернуться в чтение одной кнопкой.
                if (playing) pausePlayback(keepFocus = true)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                scrubbing = false
                val p = sb?.progress ?: return
                jumpToGlobal(p)
            }
        })

        // 30.10.2026: встали на ползунок заново (пальцем или фокусом диктора) —
        // снова полная подпись «прочитано N%», даже если короткое число осталось
        // от прошлого прокручивания.
        binding.seekProgress.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && sliderAdjusting) {
                binding.seekProgress.removeCallbacks(sliderAdjustReset)
                sliderAdjustReset.run()
            }
        }
        installSliderState()

        // #38 шаг 2: если книга уже читается БЕЗ окна (мы вышли из неё, а голос
        // продолжил — см. ReaderEngine.windowGoneWhilePlaying), новое окно не
        // переразбирает файл и не сбрасывает позицию: оно рисуется вокруг живого
        // чтения движка и попадает туда, где книга сейчас звучит. Открывают
        // ДРУГУЮ книгу — гасим живую (close) и открываем как обычно.
        val liveUri = ReaderEngine.liveWindowlessUri()
        val requested = intent.getStringExtra(EXTRA_URI)
        // 29.09.2026 (разобрано по журналу тестера, 11:41): «открылась новая
        // книга, а кусок старой остался». Движок держит книгу не только когда
        // чтение идёт без окна — книгу НА ПАУЗЕ он тоже оставляет себе (msg4629,
        // [ReaderEngine.keepCardWhenWindowGone]), а окно над ней открывается новое.
        // Раньше решение принималось только по [liveUri], и такая книга проходила
        // мимо: движок оставался с прежней книгой, окно уже называлось новой, и
        // «читать» звучал старый текст — вместе с фразой, отложенной на паузе.
        // Теперь смотрим на сам движок: он держит книгу, а просят другую —
        // отпускаем прежнюю сразу (её звук гаснет вместе с плеером) и открываем
        // новую с нуля.
        val heldBook = ReaderEngine.book
        val heldUri = if (heldBook != null) ReaderEngine.currentUri else null
        val otherBook = requested != null && heldBook != null && requested != heldUri
        // 30.09.2026, жалоба Сержа: «она читала, потом я зашёл в неё и чтение
        // прервалось» (журнал 15:53:56). Он вышел из книги на полку и снова открыл
        // ту же книгу: окно создаётся РАНЬШЕ, чем успевает закрыться прежнее, а
        // [ReaderEngine.liveWindowlessUri] отвечает null, пока прежнее окно ещё
        // числится хозяином (host != null). Из-за этого мы уходили в ветку «окно
        // переоткрывают без живого чтения», гасили движок (close: «фокус отдан»,
        // «закрываю плеер», служба destroy) — и книга замолкала, а чтение заново не
        // начиналось (автоматическое чтение выключено).
        // Теперь смотрим на САМ движок: если он держит ту же книгу, которую просят
        // показать (или место не названо вовсе), окно подключается к живому чтению
        // и ничего не гасит.
        val sameHeldBook = heldBook != null && (requested == null || requested == heldUri)
        if (sameHeldBook || (!otherBook && liveUri != null && (requested == null || requested == liveUri))) {
            rejoinLiveReading()
        } else {
            // #38: «сердце» чтения — плеер, состояние, цикл, аудиофокус — живёт в
            // движке ReaderEngine. Окно лишь подключается к нему и рисует по его
            // событиям (см. ReaderEngine.Host). attach создаёт плеер и ставит
            // MediaSessionService.listener на команды движка.
            if (heldBook != null) {
                // Прежнюю книгу бросаем ради другой (или окно переоткрывают без
                // неё): сначала фиксируем её место в записи (вдали от окна позиция
                // шла вперёд только в prefs), потом отпускаем движок целиком.
                ReaderEngine.savePosition()
                ReaderEngine.close()
            }
            ReaderEngine.attach(application)
            ReaderEngine.host = this
            // Название книги из записи в шапку — до показа окна (msg1725/1736).
            restoreEngineAndVoice()
            restoreSession()
        }
        // Android 13+: медиа-уведомление в шторке требует разрешения.
        requestNotificationPermission()

        // msg2233/2239: на Android 16 (targetSdk 36) «назад» гонится в
        // predictive-back диспетчер; без явного callback системный default
        // может закрыть читалку сам, минуя onBackPressed (и тогда полка снизу
        // не получит suppress — авто-открытие вернёт «в книгу»). Тот же фикс,
        // что окнам-секциям (SectionActivity): явный OnBackPressedCallback.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Открыта шторка голоса — «назад» сначала закрывает её.
                if (voicePanelOpen()) {
                    hideVoicePanel()
                    return
                }
                // Открыта панель поиска — «назад» сначала закрывает её, а не
                // выходит из книги (системная кнопка и жест работают одинаково).
                if (book != null && searchPanelOpen()) {
                    closeSearchPanel()
                    return
                }
                if (fromCatalog) {
                    finish()
                    return
                }
                val exit = prefs.getString(KEY_EXIT, EXIT_LIBRARY)
                if (exit == EXIT_LIBRARY) {
                    // «В список книг»: хост под читалкой показывает Библиотеку;
                    // suppress гасит авто-открытие последней книги.
                    startLibrary()
                } else {
                    // «На рабочий стол»: сворачиваем задачу (полка под читалкой).
                    moveTaskToBack(true)
                }
            }
        })
    }

    /** На Android 13+ спрашиваем разрешение на уведомления (показывает
     *  медиа-карточку читалки в шторке). Один раз, молча, без повторных
     *  нытьев — если отклонит, управление всё равно работает через
     *  системные media-кнопки. */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    override fun onStart() {
        super.onStart()
        // Полку спасали из повреждённого реестра: говорим и здесь, иначе человек,
        // попавший при запуске сразу в читалку, про порчу не услышал бы вовсе
        // (19.12.2026, см. [BookStore.takeRecoveryNote]).
        BookStore.takeRecoveryNote(this)?.let { binding.tvHeader.showStatus(it) }
        // msg5220: первый запуск после обновления — старые настройки шага и
        // режима глав переезжают в действия кнопок (до первого чтения имён).
        migrateReaderButtons()
        // msg5295: следом уровень «главы» кнопки гарнитуры переезжает в сам шаг
        // (читает уже перенесённый migrateReaderButtons ключ CH_NAV).
        migrateHeadsetStep()
        // 28.09.2026: «умный шаг» убран — у тех, кто успел его назначить, переносим
        // жест на «абзац», иначе он молча ничего бы не делал.
        migrateSmartStep()
        // Возврат из экрана настроек: там могли поменять, какие элементы
        // читалки показывать, скорость и голос — применяем к живой книге.
        applyReaderUi()
        // 07.10.2026: и режим системных кнопок — его тоже могли переключить в
        // настройках. Зовём с проверкой факта: полосу система вправе была вернуть
        // сама, пока окна не было (см. ReaderBars.apply).
        ReaderBars.sync()
        // 29.09.2026: панель «Голос» остаётся открытой, пока режим ролей
        // переключают в окне «Чтение по ролям» (оно встаёт поверх читалки).
        // Строки и галочку берём из настроек заново: иначе панель показывала бы
        // прежний режим, и следующее касание галочки переключало бы его не туда.
        if (binding.voicePanel.isVisible) voicePicker?.refresh()
        // msg5220: имена и короткие подписи четырёх кнопок читалки — по их
        // текущим действиям (вернулись из читалки после долгого нажатия —
        // переименовываем).
        updateButtonNames()
        refreshSpeedValue()
        // Карточка рождается только когда книга реально начала читаться
        // (startSpeakingCurrent) — msg1779: при просто открытой, но молчащей
        // книге её появление TalkBack озвучивает как «мусор». При возврате в
        // ридер добиваем сервис до актуального состояния, только если мы играли
        // (процесс мог быть пересоздан). Слушатель медиа-сессии уже стоит
        // движком (attach в onCreate).
        if (book != null && playing) ensureMediaService(true)
        // Голос «по умолчанию» трогаем, только если у книги нет своего голоса —
        // иначе затрём запомненный для книги (voiceName показывает активный).
        val own = currentBookRecord()?.voice
        if (own == null) voiceName = prefs.getString(KEY_VOICE, null)
        if (book != null) {
            player.speed = currentSpeed()
            player.pitch = prefs.getFloat(KEY_PITCH, 1f)
            player.volume = prefs.getFloat(KEY_VOLUME, 1f)
            updateStats() // возврат из настроек: скорость могла поменяться.
        }
        // #98/#99: слушатели живут, пока ридер на экране (вешает движок).
        ReaderEngine.onWindowStart()
    }

    override fun onStop() {
        super.onStop()
        ReaderEngine.onWindowStop()
    }

    // ---------------- Открытие и сохранение книги ----------------

    /** Плеер, если движок ещё подключён к окну. null — читалка успела закрыться,
     *  и [ReaderEngine.player] уже обнулён ([ReaderEngine.close]). Отложенные
     *  хвосты переключения движка обязаны это проверять: msg5857 — книга не
     *  открылась, окно ушло на полку, а обработчик переключения ещё не сработал,
     *  и обращение к player уронило приложение. */
    private val livePlayer: SpeechPlayer?
        get() = ReaderEngine.player

    private fun restoreEngineAndVoice() {
        val savedEngine = prefs.getString(KEY_ENGINE, null)
        val defaultEngine = player.defaultEngine
        if (savedEngine != null && savedEngine != defaultEngine) {
            player.setEngine(savedEngine) { ok ->
                handler.post {
                    // Окно могло закрыться, пока движок переключался: голос
                    // выставится при следующем открытии книги.
                    val p = livePlayer ?: return@post
                    if (ok) {
                        voiceName?.let { p.selectVoice(it) }
                    } else {
                        // 17.11.2026, журнал тестера 18:14:38: её движок
                        // `dev.msvoice.tts` ответил `init status=-1` (телефон в
                        // этот момент убивал процессы по нехватке памяти) — и мы
                        // СТИРАЛИ её выбор движка из настроек, причём молча: ни
                        // одной строки в журнале. Дальше читалка говорила
                        // системным, а человек слышал «синтезатор сам
                        // переключился на Google». Отказ на одном запуске — не
                        // повод забывать выбор: сейчас читаем системным, при
                        // следующем открытии книги снова пробуем её движок.
                        //
                        // 19.11.2026, решение Сержа («уберём совсем подмену,
                        // просто скажем, что синтезатор не отвечает»): системным
                        // БОЛЬШЕ НЕ ЧИТАЕМ. Это и было её «переключился на
                        // Google»: её движок один раз не поднялся, и книга
                        // поехала чужим голосом. Теперь говорим словами
                        // ДИКТОРОМ (он не зависит от движка чтения), а выбор
                        // человека остаётся в силе.
                        Diag.log(
                            this, "tts",
                            "выбранный движок $savedEngine не поднялся — подменять не буду: " +
                                "говорю словами, выбор оставляю в силе"
                        )
                        binding.sentenceList.showStatus(TtsHealth.stopText(this))
                    }
                }
            }
        } else {
            voiceName?.let { player.selectVoice(it) }
        }
    }

    // msg1739: момент появления окна читалки и какой window title в этот момент —
    // чтобы понять, успевает ли setTitle до объявления окна скринридером.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            Diag.log(this, "a11y", "окно читалки в фокусе; window title = «${title}»")
            // msg5931: система вправе вернуть системные кнопки сама (уход в фон и
            // возврат) — решение принимаем заново, а не помним с прошлого раза.
            ReaderBars.reapply()
            // 07.10.2026: книга могла дочитаться, пока экран был погашен, — вопрос
            // «удалить?» ждал именно этого момента.
            maybeShowEndAsk()
        }
    }

    private fun restoreSession() {
        val u = intent.getStringExtra(EXTRA_URI) ?: prefs.getString(KEY_URI, null)
        if (u == null) {
            showEmpty()
            return
        }
        currentUri = u
        val bookUri = u.toUri()
        currentName = bookNameOf(bookUri)
        // 30.09.2026: имя книги — ключ книжных правил и книжных знаков реплики.
        // Пишем его в журнал: пустое имя ломало их молча, и по журналу это не
        // читалось вовсе (жалоба Сержа «нажал „убрать такие строки“ — не убралось»).
        Diag.log(
            this, "activity",
            "имя книги для правил: «${currentName ?: "?"}» (${bookUri.scheme})",
        )
        // msg1245/1246: открытие книги всегда стартует с места из её записи (или
        // из prefs), а не с того, что передал интентом экран-открыватель. Страница
        // каталога держит запись на момент ПЕРВОГО рендера (0/0), пересоздание
        // задачи — старый интент: пока читали, запись ушла вперёд, а повторный
        // вход нёс старое 0/0 и прыгал в начало. Из библиотеки запоминалось —
        // там список перечитывается при каждом возврате. Явный переход в место
        // (цитата из QuotesActivity: EXTRA_EXPLICIT_PLACE) открывает где указано.
        val explicit = intent.getBooleanExtra(EXTRA_EXPLICIT_PLACE, false)
        val rec = if (explicit) null else BookStore.byUri(this, u)
        // #38 шаг 2: чтение без окна пишет место в prefs на КАЖДОМ прочитанном
        // предложении, а в запись книги — только при паузе/выходе/конце. Поэтому
        // для книги, которая открывалась/слушалась последней (KEY_URI совпадает),
        // место из prefs всегда свежее записи: у новой книги запись так и стоит
        // на (0,0), и перезапуск вернул бы её в начало. Для любой ДРУГОЙ книги
        // место по-прежнему из записи (msg1245).
        val sameAsLast = u == prefs.getString(KEY_URI, null)
        val ch: Int
        val s: Int
        if (explicit) {
            ch = intent.getIntExtra(EXTRA_CHAPTER, 0)
            s = intent.getIntExtra(EXTRA_SENTENCE, 0)
        } else if (sameAsLast) {
            ch = prefs.getInt(KEY_CHAPTER, 0)
            s = prefs.getInt(KEY_SENTENCE, 0)
            // msg4322: к месту добавлен процент ИЗ ЗАПИСИ КНИГИ — та цифра, которую
            // показывает полка. Расхождение с местом сразу видно в логе.
            Diag.log(
                this, "activity",
                "место из prefs (последняя книга): глава $ch, предл. $s (в записи ${rec?.readPct ?: -1}%)"
            )
        } else if (rec != null) {
            ch = rec.chapter
            s = rec.sentence
            Diag.log(this, "activity", "место из записи: глава $ch, предл. $s (${rec.readPct}%)")
        } else {
            ch = prefs.getInt(KEY_CHAPTER, 0)
            s = prefs.getInt(KEY_SENTENCE, 0)
        }
        // msg2093: книга открывается на сохранённом месте (не по явному переходу
        // из цитаты) — вооружаем откат при старте. Внутри openBook, после разбора.
        openBook(u.toUri(), ch, s, rewindOnOpen = !explicit)
        // msg1725/1721/1736: заголовок книги — в шапке с ПЕРВОГО кадра. Пока файл
        // разбирается, у окна нет своего имени, и при показе скринридер объявляет
        // имя приложения («BookVoice»); поздний фокус (после разбора) не перебивает,
        // а при открытии перенос фокуса Jieshuo и вовсе роняет (лог 0.3.77).
        // У FBReader верх — панель с названием книги, оно читается при входе.
        // Если название известно сразу (книга из записи) — ставим его в tvHeader
        // до показа окна и делаем именем окна (announceWindowTitle → текст события
        // TYPE_WINDOW_STATE_CHANGED). Когда название узнаётся только после разбора
        // файла (внешний файл без записи), озвучим его по готовности в openBook
        // (headerAnnouncedAtOpen=false).
        // displayTitle (msg2559): своё название из «Переименовать» важнее
        // метаданных, метаданные — важнее имени файла. Для записи оно есть
        // всегда, так что окно не остаётся с label приложения даже у книг без
        // встроенного названия (например PDF).
        if (rec != null && ReaderEngine.book == null) {
            // msg4809/4811: в шапке название книги — заголовком, автор — второй
            // строкой ОТДЕЛЬНЫМ элементом (свайп вправо от названия). Имя окна —
            // только название: при входе объявляется книга.
            val line = rec.displayTitle
            setReaderHeader(line, rec.author)
            // msg1736/1739: название книги = window title окна читалки. Ставим ДО
            // показа окна — при появлении объявится книга, а не label приложения.
            setTitle(line)
            headerAnnouncedAtOpen = true
            Diag.log(this, "a11y", "имя окна читалки (setTitle) = «$line»")
        } else if (rec != null) {
            // 29.09.2026: движок ещё держит книгу — имя новой в шапку НЕ ставим.
            // Жалоба тестера «открылась новая книга, а кусок старой остался» в
            // журнале выглядела ровно так: заголовок новой книги, а сохранялось и
            // звучало место прежней. Имя поставит openBook, когда книга правда
            // откроется (refreshChrome по фактической книге движка).
            Diag.log(
                this, "activity",
                "движок ещё держит книгу «${ReaderEngine.currentName ?: "?"}» — " +
                    "имя новой книги поставим после её открытия",
            )
        }
    }

    /** #38 шаг 2: книга уже читается в движке БЕЗ окна (мы вышли из неё, голос
     *  продолжил, см. windowGoneWhilePlaying). Новое окно рисуется вокруг живого
     *  состояния: файл не переразбираем, чтение не перезапускаем — голос звучит
     *  как звучал, а окно показывает место, где книга сейчас. Заголовок в шапке
     *  и имя окна — название живой книги, с первого кадра (msg1725/1736). */
    private fun rejoinLiveReading() {
        ReaderEngine.attach(application)
        ReaderEngine.host = this
        headerAnnouncedAtOpen = true
        // 07.10.2026, жалоба Сержа «стоит „скрывать системные кнопки, пока
        // открыта книга“, а они всё равно показываются». Окно вернулось к ЖИВОЙ
        // книге — а книга в нём открыта, значит и признак обязан встать. Прежде
        // [ReaderBars.bookOpened] звался только на холодном открытии
        // ([openBook]), и на возврате к книге (шторка, настройки, авто-открытие
        // последней книги) режим «пока открыта книга» молча ничего не прятал.
        ReaderBars.bookOpened()
        val explicit = intent.getBooleanExtra(EXTRA_EXPLICIT_PLACE, false)
        val eCh = intent.getIntExtra(EXTRA_CHAPTER, 0)
        val eS = intent.getIntExtra(EXTRA_SENTENCE, 0)
        // Пока новое окно рисуется вокруг живой книги, любой goTo(0,0) — тот же
        // авто-сброс, что при холодном открытии (0.3.46, msg2064): перерисовка
        // шлёт переход к началу, и без guard он затирает живое место и гонит
        // чтение с первой главы. Держим guard на время отрисовки, как openBook.
        openingWindow = true
        refreshChrome()
        loadChapter()
        openingWindow = false
        // msg3081+: окно вернулось к живой книге — пересобираем ячейки панели,
        // как при обычном открытии (состав недавних мог устареть).
        rebuildQuickPanel()
        // Цитата (EXTRA_EXPLICIT_PLACE): намеренный переход на указанное место
        // живой книги — уже после guard, чтобы переход к (0,0) из цитаты прошёл.
        // goTo сам остановит/продолжит чтение по состоянию.
        if (explicit) goTo(eCh, eS)
        // Сервис мог прилечь, пока окна не было, — добиваем до живого состояния.
        if (playing) ensureMediaService(true)
        // 0.4.84 (msg7012): окно показали — заново публикуем состояние сеанса.
        // Опыт по жалобе «после YouTube двойное касание не начинает чтение»:
        // систему надо лишний раз ткнуть в то, что сеанс жив, иначе медиа-клавишу
        // она отдаёт YouTube. Помогает не всегда (кто играл последним, тот и
        // получает клавишу), поэтому у текста есть своё действие «Читать».
        if (!MediaSessionService.isUp()) ensureMediaService(false)
        MediaSessionService.setPlaying(playing)
        // 0.4.84 (msg7010): «Читать автоматически» действует и на возврат к живой
        // книге: раньше холодное открытие читало само, а возврат к книге на паузе
        // молчал — и человек оставался перед молчащей книгой, а жест не помогал
        // (медиа-клавиша уходила последнему игравшему приложению).
        if (!playing && prefs.getBoolean(KEY_AUTO_START, true) &&
            !ReaderEngine.sleepWaiting && !ReaderEngine.pausedByFaceDown &&
            !ReaderEngine.pausedByFocusLoss
        ) {
            Diag.log(this, "activity", "возврат к книге: «читать автоматически» — начинаю чтение")
            maybeAutoStart()
        }
        // 24.09.2026: окно вернулось к книге и чтение стоит — готовим звук
        // первой фразы заранее, чтобы «читать» начиналось со звука (при живом
        // чтении вызов ничего не делает).
        ReaderEngine.prewarmCurrent()
        Diag.log(this, "activity", "rejoin: окно вернулось к живой книге «${book?.title}»")
    }

    /** msg5475/5499: файл не открылся — скан-PDF без текстового слоя, PDF под
     *  паролем, нечитаемый формат. Говорим причину и УХОДИМ назад (на полку, в
     *  каталог или в то приложение, откуда книгу открыли), а не оставляем пустое
     *  окно читалки: раньше тут был showEmpty(), и окно надо было закрывать
     *  руками. Сергей выбрал этот вариант — «сказал и вернулся» — вместо окна с
     *  кнопкой «Понятно» (msg5499). Тост гаснет сам, окно тоста живёт отдельно от
     *  активити, поэтому finish() его не снимает. */
    private fun failOpen(message: String) {
        // msg5857: адрес книги в строке отказа — иначе по логу не понять, ЧТО
        // именно не прочиталось (своя копия, ссылка чужого проводника, файл из
        // выбранной папки), а это первое, что нужно при разборе.
        Diag.log(this, "activity", "не открылось: $message — возвращаюсь назад; адрес: $currentUri")
        toast(message)
        Vibra.error(this)
        finish()
    }

    private fun showEmpty() {
        adapter.clear()
        adapterBook = null
        closeSearchPanel()
        refreshChrome()
    }

    /** Уйти на полку — дом приложения (редизайн msg1676+). Библиотека это
     *  КОРНЕВОЕ окно задачи; между ним и ридером может лежать окно Каталога
     *  (книга открыта из каталога) — уходим на корень CLEAR_TOP, чтобы снять
     *  всё, что поверх полки. Место сохранено (onPause). Если голос звучит —
     *  #38 шаг 2: он продолжает читать без окна, на полке (onDestroy зовёт
     *  windowGoneWhilePlaying); если книга на паузе — карточка в шторке остаётся
     *  и ждёт владельца (msg4629, windowGoneWhilePaused); гаснет всё как раньше
     *  (close) только когда книги нет или он сам вышел «Выходом». */
    private fun startLibrary() {
        // Полка показывается не «с рабочего стола» — авто-открытие книги гасим.
        LibraryActivity.suppressNextAutoOpen = true
        startActivity(
            Intent(this, LibraryWindowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    /** Уйти в «Настройки» — окно поверх (редизайн msg1676+). msg2264: ридер НЕ
     *  закрывается (раньше finish() снимал его, и под окном оказывалась полка —
     *  выход из Настроек вёл «в библиотеку»). Теперь книга остаётся под окном,
     *  как у «Цитат» из читалки (msg1767): закрытие Настроек возвращает в книгу.
     *  Полка под нами — только когда пришли из неё (там окно запускает полка,
     *  не этот метод). Смена скорости/голоса применяется к книге по возврату
     *  в onStart (applyReaderUi); на лету есть и «⋮ → Голос чтения». */
    private fun startSettingsTab() {
        startActivity(Intent(this, SettingsWindowActivity::class.java))
    }

    /** Книга открыта из каталога? Тогда «назад» возвращает в тот же экран
     *  каталога (он лежит под читалкой в стеке), а не в список библиотеки. */
    private val fromCatalog: Boolean
        get() = intent.getBooleanExtra(EXTRA_FROM_CATALOG, false)

    /** msg4665: книга скачана из сетевой библиотеки в формате, который BookVoice
     *  не читает. Говорим об этом прямо: «формат не поддерживается или файл
     *  повреждён» читается как поломка, хотя файл цел — просто открыть его можно
     *  другой программой. null — формат обычный, отвечает общая фраза. */
    private fun unreadableFormatMessage(): String? {
        val name = currentName?.lowercase(Locale.ROOT) ?: return null
        val ext = UNREADABLE_EXTS.firstOrNull { name.endsWith(".$it") } ?: return null
        return getString(R.string.book_format_unreadable, ext.uppercase(Locale.ROOT))
    }

    /** Файла по адресу книги нет вовсе: книгу удалили, перенесли или переименовали,
     *  а запись на полке осталась. Это НЕ «файл повреждён» — раньше на пропавшую
     *  книгу отвечали общей фразой про формат (журнал Сергея 28.09.2026), и человек
     *  шёл искать поломку там, где её нет. Причину отдаём текстом, чтобы [failOpen]
     *  сказал её вместо общей; null — файл на месте или проверить нечем. */
    private fun fileGoneReason(uri: Uri): String? = runCatching {
        val name = currentName ?: uri.lastPathSegment ?: uri.toString()
        when (uri.scheme) {
            "file" -> {
                val f = uri.path?.let { File(it) }
                if (f != null && f.isFile) null else getString(R.string.book_file_missing, name)
            }
            // content:// (своя папка, чужой проводник): спрашиваем провайдера,
            // откроется ли поток вовсе — читать при этом ничего не нужно.
            "content" -> {
                val ok = contentResolver.openInputStream(uri)?.use { true } ?: false
                if (ok) null else getString(R.string.book_file_missing, name)
            }
            else -> null
        }
    }.getOrElse { getString(R.string.book_file_missing, currentName ?: uri.toString()) }

    /** Книга не открылась потому, что лежит во внешнем хранилище, а «Доступа ко
     *  всем файлам» нет. 14.10.2026, журнал Сержа: после обновления системы
     *  (Android 16 → 17) доступ снялся, и PDF из /sdcard/Books отвечал
     *  «формат не поддерживается или файл повреждён» — файл был целый, читать
     *  его было нечем. Промах виден только на внешних книгах (их на полке 26):
     *  своя копия внутри приложения читается всегда. null — причина не в
     *  доступе. */
    private fun accessBlockedReason(uri: Uri): String? {
        if (AllFiles.granted(this)) return null
        if (uri.scheme != "file") return null
        val path = uri.path ?: return null
        if (!BookStore.externalPath(path)) return null
        return getString(R.string.book_file_no_access, currentName ?: uri.lastPathSegment ?: path)
    }

    /** Сказать причину и САМОМУ открыть «Доступ ко всем файлам». Окно читалки
     *  закрываем тем же порядком, что и [failOpen]: книга не открылась — пустого
     *  окна человек видеть не должен.
     *
     *  24.10.2026, просьба Сержа: «мне нужно, чтобы приложение само зашло, куда
     *  нужно, а я просто нажал галочку разрешить». Прежде здесь было наше окно с
     *  кнопкой «Открыть настройки» — лишний шаг и лишние слова. Своего окна
     *  «Разрешить/Запретить» для этого разрешения в Android нет вовсе, поэтому
     *  сразу открываем системный экран доступа; он же и есть единственный вход. */
    private fun askAllFiles(reason: String) {
        Diag.log(
            this, "activity",
            "нет доступа ко всем файлам — книга не открылась; адрес: $currentUri"
        )
        toast(reason)
        binding.tvHeader.showStatus(reason)
        // Пауза — чтобы объявление успело начаться: экран настроек забирает звук.
        binding.tvHeader.postDelayed({
            AllFiles.openSettings(this)
            finish()
        }, 1200)
    }

    private fun openBook(uri: Uri, chapter: Int, sentence: Int, rewindOnOpen: Boolean = false) {
        // 29.09.2026: другой книге — другой звук, и сразу. Пока новая книга
        // разбирается (тяжёлый PDF — секунды), прежняя не должна звучать: тестер
        // слышал «кусок старой книги» уже после того, как открылась новая. Гасим
        // звук до разбора; ниже, когда книга правда откроется, тот же stop идёт
        // ещё раз — он уже ничего не делает, но пусть остаётся на месте.
        if (book != null) {
            playing = false
            ReaderEngine.player?.stop()
            Diag.log(this, "activity", "открываю книгу — прежнее чтение остановлено")
        }
        // msg2679: новое открытие снимает неисполненное «Читать» прошлого раза.
        playWantedWhileLoading = false
        // msg2679: пока книга разбирается в фоне, кнопку «Читать» держим активной
        // (refreshChrome с book==null её бы выключил) — нажатие в это окно обязано
        // регистрироваться и вести к очереди старта, а не глотаться молча.
        bookLoading = true
        // msg2849: каждое новое открытие начинает с чистого флага долгой загрузки.
        longLoadFired = false
        binding.btnPlayPause.isEnabled = true
        // msg2685: книга открывается дольше ~2с — один раз сообщаем голосом и
        // лёгкой вибрацией, чтобы не казалось, что приложение зависло. Таймер
        // одноразовый: книга готова раньше — объявление не звучит (bookLoading
        // уже false). 30.09.2026: галочки «Сообщать, если книга открывается
        // долго» больше нет — сообщаем всегда (Серж: раздел «Чтение» покомпактнее,
        // а это только вежливое слово на долгом открытии).
        handler.postDelayed({
            if (!isFinishing && bookLoading) {
                Diag.log(this, "activity", "долгая загрузка (>2с) — объявляю (msg2685)")
                // msg3142: для PDF говорим правду о том, что происходит (извлечение
                // текста); для остальных форматов — общая фраза.
                val longLoadText =
                    if (looksLikePdf(uri)) getString(R.string.long_load_pdf_speech)
                    else getString(R.string.long_load_speech)
                binding.tvHeader.showStatus(longLoadText)
                Vibra.confirm(this)
                // msg2849: сработал блок «подождите» — загрузка точно была
                // долгой; по готовности книги добавим звуковой «готово».
                longLoadFired = true
            }
        }, 2000)
        // msg1739: «Открываю…» убрано — скринридер читал тост при входе и перебивал
        // объявление названия книги (в FBReader при открытии нет «открытия», есть
        // название). Имя окна уже несёт название (restoreSession → setTitle).
        Thread {
            val t0 = System.currentTimeMillis()
            // Файла по адресу может не быть вовсе (книгу удалили или перенесли, а
            // запись на полке осталась). Это НЕ «файл повреждён», и говорим мы об
            // этом отдельной фразой — см. fileGoneReason.
            lastOpenWhy = null
            lastReadError = null
            val gone = fileGoneReason(uri)
            // 15.10.2026: место, с которого открываем книгу, чистка может сдвинуть
            // (она выбрасывает строки) — пересчитываем его по карте [StructureClean]
            // сразу после разбора и дальше пользуемся уже новыми координатами.
            var startChapter = chapter
            var startSentence = sentence
            val doc = try {
                // msg3081+: тяжёлый разбор (большой PDF) кэшируем на диск. Первое
                // открытие — разбор, повторное — готовый текст из кэша (BookCache.get
                // сам проверяет, что файл книги не менялся).
                if (gone != null) null else BookCache.get(this, uri) ?: readBook(uri)?.let { fresh ->
                    // 15.10.2026: ОБЩИЙ РАЗБОР СТРУКТУРЫ — один шаг на все форматы
                    // ([StructureClean]): убрать мусорные строки и разделители сцен,
                    // склеить рваные строки, найти главы там, где их нет. Зовём
                    // ТОЛЬКО для свежего разбора и ДО записи в кэш: тогда книга всюду
                    // идёт уже разобранной. Режим и части разбора — в [ParsePrefs]:
                    // у книги может быть своя отметка «как в файле».
                    val bookUri = uri.toString()
                    if (ParsePrefs.modeForBook(this, bookUri) == ParsePrefs.MODE_RULES) {
                        val cleaned = StructureClean.clean(fresh, ParsePrefs.parts(this))
                        Diag.log(this, "parse", cleaned.stats.toLog())
                        // Место чтения: карта отдаёт новые координаты, а если
                        // структура глав изменилась (карты нет) — оставляем как было.
                        cleaned.remap?.invoke(startChapter, startSentence)?.let { p ->
                            startChapter = p.first
                            startSentence = p.second
                        }
                        cleaned.doc
                    } else {
                        Diag.log(this, "parse", "разбор структуры выключен — книга как в файле")
                        fresh
                    }
                }
            } catch (_: Exception) {
                null
            }
            // msg3081+: разбор занял долго и книга настоящая (есть текст) — кладём
            // разобранный текст в кэш, чтобы следующий раз открыть почти мгновенно.
            val elapsed = System.currentTimeMillis() - t0
            if (doc != null && BookCache.isSlow(elapsed) && doc.hasText) {
                runCatching { BookCache.put(this, uri, doc) }
            }
            // Глобальная нумерация предложений и накопительные слова считаем
            // в фоне — на больших книгах это не должно дёргать интерфейс.
            val prog = doc?.let { computeProgressIndexes(it) }
            // msg6042: серия книги — дозаполняем запись полки, если её там ещё нет
            // (скан папки проходит не у всех). Читаем только начало файла и только
            // пока запись не проверена — см. [seriesFillFor].
            val seriesUpd = seriesFillFor(uri)
            handler.post {
                // Запись книги можно обновлять и до проверок ниже: это просто
                // метаданные полки, к движку и разбору они отношения не имеют.
                seriesUpd?.let { runCatching { BookStore.upsert(this, it) } }
                // 16.10.2026: разбор достал название с титульного листа — если на
                // полке стоит имя файла, заменяем его настоящим названием.
                doc?.let { d -> runCatching { fixShelfTitleFromDoc(d) } }
                // msg2679: разбор кончился — состояние загрузки снято, дальше
                // refreshChrome сам решает по факту (есть книга или пусто).
                bookLoading = false
                // msg2787: окно закрыли, пока книга разбиралась (выход на полку и
                // т.п.) — движок уже отключён (player пуст), трогать его нельзя:
                // запоздавший результат разбора тихо игнорируем, иначе падение
                // «ReaderEngine не подключён» на плеере.
                if (isDestroyed || isFinishing || ReaderEngine.player == null) return@post
                if (doc == null) {
                    Diag.log(this, "activity", "разбор не удался: ${lastOpenWhy ?: "без подробностей"}")
                    // Причина может быть не в файле, а в доступе: без «Доступа ко
                    // всем файлам» внешняя книга не читается вовсе, и говорить
                    // про формат — значит отправлять человека искать поломку в
                    // целом файле (см. [accessBlockedReason]).
                    val blocked = accessBlockedReason(uri)
                    if (blocked != null) {
                        askAllFiles(blocked)
                        return@post
                    }
                    failOpen(gone
                        ?: unreadableFormatMessage()
                        ?: "Не удалось открыть: формат не поддерживается или файл повреждён")
                    return@post
                }
                // Разметка книги была сломана, и разбор пошёл только после починки
                // (см. BookParser.repairBrokenTags): по этой строке в журнале видно,
                // сколько таких книг приходит из сетевых библиотек.
                if (BookParser.lastRepaired) {
                    Diag.log(this, "activity", "разметка книги была сломана — открыл после починки: $currentName")
                }
                // PDF, который распознан, но текст не извлекается (скан/пароль) —
                // показываем конкретную причину, а не общую ошибку (msg727-752).
                val unreadableRes = doc.unreadable?.let {
                    when (it) {
                        BookDocument.Unreadable.PDF_NO_TEXT_LAYER -> R.string.pdf_no_text_layer
                        BookDocument.Unreadable.PDF_ENCRYPTED -> R.string.pdf_encrypted
                        BookDocument.Unreadable.PDF_OUT_OF_MEMORY -> R.string.pdf_out_of_memory
                    }
                }
                if (unreadableRes != null) {
                    failOpen(getString(unreadableRes))
                    return@post
                }
                if (!doc.hasText) {
                    failOpen(unreadableFormatMessage()
                        ?: "Не удалось открыть: формат не поддерживается или файл повреждён")
                    return@post
                }
                currentUri = uri.toString()
                book = doc
                // msg5931: книга открылась — в режиме «скрывать, пока открыта
                // книга» системная полоса уходит вместе с ней.
                ReaderBars.bookOpened()
                if (prog != null) {
                    chapterStart = prog.first
                    cumWords = prog.second
                }
                chapterIdx = startChapter.coerceIn(0, doc.chapters.size - 1)
                sentenceIdx = if (chapterIdx == startChapter && startChapter in 0..doc.chapters.lastIndex) {
                    startSentence.coerceIn(0, doc.chapters[chapterIdx].sentences.size - 1)
                } else 0
                // msg1139: запоминаем, откуда книга открылась, и что навигации ещё
                // не было — по этому отличаем сброс позиции к началу от выбора.
                restoredPlace = Place(chapterIdx, sentenceIdx)
                userMoved = false
                // 0.3.46: синхронный хвост открытия — никаких действий читателя ещё
                // нет, поэтому goTo(0,0) в это окно — авто-сброс, а не выбор.
                openingWindow = true
                // msg1119: фиксируем, КУДА реально открылась книга — видно в diag.log,
                // если сохранённое место всё же не совпадёт с восстановленным.
                Diag.log(this, "activity", "книга открылась: глава $chapterIdx, предл. $sentenceIdx")
                registerOpen(doc)
                // prefs-место обязано стать местом ИМЕННО этой книги (KEY_URI уже
                // указывает на неё): иначе после перезапуска приложение подхватит
                // место предыдущей книги (restoreSession выбирает по KEY_URI).
                ReaderEngine.persistPosition()
                // Новая книга — история переходов (#101), выделение (#105) и
                // режим чтения куска (#106) больше недействительны.
                backStack.clear()
                finishSelection()
                rangeEnd = null
                voiceMissingAnnounced = false
                playing = false
                player.stop()
                refreshChrome()
                // msg3081+: книга открылась (или переключились на неё из панели) —
                // пересобираем ячейки быстрого доступа: только что открытая книга
                // становится самой свежей недавней.
                rebuildQuickPanel()
                // msg2691: книга открылась (разбор завершился) — лёгкая вибрация
                // как тактильный маркер готовности: после долгой загрузки понятно,
                // что открытие закончилось, даже если голос ещё молчит.
                Vibra.confirm(this)
                // msg2849: загрузка была долгой (>2с, сработал «подождите») и ничего
                // другого сейчас не заговорит — играем короткий мелодичный «готово».
                // Вибрация в конце долгого ожидания неотличима от вибрации «ещё
                // грузится», звук — отличим. Пропускаем, когда готовность и так
                // озвучится сама: чтение стартует (авто-старт или ждали «Читать» —
                // первое слово книги и есть сигнал), либо сейчас произнесут название
                // книги (внешний файл, headerAnnouncedAtOpen=false — озвучка через
                // 300мс ниже). Бип под свою же речь лезть не должен.
                if (longLoadFired && !playWantedWhileLoading
                    && !prefs.getBoolean(KEY_AUTO_START, true)
                    && headerAnnouncedAtOpen) {
                    Diag.log(this, "activity", "долгая загрузка закончилась — сигнал «готово» (msg2849)")
                    SoundFx.ready(this)
                }
                loadChapter()
                // msg2093: книга открылась на сохранённом месте (не из цитаты) —
                // вооружаем откат при старте. Первый реальный старт чтения начнётся
                // на N предложений раньше; движок сам не даст откату уехать в
                // сохранённое место, пока чтение не дочитает до него.
                if (rewindOnOpen) ReaderEngine.armStartRewind()
                // msg1840 (0.3.88): карточку рождаем УЖЕ при открытии книги, в
                // состоянии паузы. Причина: «управление мультимедиа» (msg1815)
                // TalkBack говорит, когда BookVoice рождает media-сессию «из
                // ниоткуда» ровно в момент первого звука. У настоящих плееров
                // (YouTube — наблюдение Сергея, msg1837) сессия живёт заранее,
                // поэтому старт звука не объявляется. Рождая карточку при
                // открытии, мы даём системе «познакомиться» с сессией до
                // нажатия «Читать» — старт чтения лишь оживляет знакомую.
                // #102: свой голос/скорость книги применяем до старта чтения.
                applyBookVoiceAtOpen()
                if (!MediaSessionService.isUp()) ensureMediaService(false)
                // 29.10.2026 (просьба Сержа): язык книги. Если текст явно не на языке
                // нынешнего голоса и у движка есть голос этого языка — спрашиваем
                // ОДИН раз про эту книгу: «поставить белорусский голос?».
                // Сам не переключаем: на смешанных и коротких книгах возможна
                // ошибка, а решать должен человек.
                val langAsked = askBookLanguage(doc)
                // Если включено «автоматически читать» — начинаем без нажатия.
                // Пока висит вопрос про язык, не начинаем: голос может смениться,
                // и первая фраза прозвучит прежним.
                if (prefs.getBoolean(KEY_AUTO_START, true) && !langAsked) maybeAutoStart()
                // msg2679: «Читать» ждали, пока книга открывалась (кнопка была
                // disabled), а авто-старт не успел или выключен — стартуем сами.
                if (playWantedWhileLoading && !langAsked) {
                    playWantedWhileLoading = false
                    if (!isFinishing && !playing && book != null) requestStart()
                }
                // msg1725: если название книги было известно до разбора (запись в
                // библиотеке, restoreSession) — оно уже в шапке с первого кадра и
                // уже озвучено при показе окна, дубль по готовности не нужен.
                // Если название узнали только теперь (внешний файл без записи) —
                // озвучиваем заголовок по готовности книги.
                if (!headerAnnouncedAtOpen) {
                    binding.tvHeader.postDelayed({
                        if (book != null && !isFinishing) {
                            // 28.09.2026, по документации: имя окна читалки даёт имя
                            // панели (его ставит setReaderHeader при каждой смене
                            // названия) — диктор объявляет его сам. Свой перенос
                            // фокуса на заголовок убран.
                            Diag.log(this, "focus", "книга готова (названия заранее не было) — имя панели обновлено")
                            setReaderHeader(docDisplayTitle() ?: getString(R.string.no_book), book?.author)
                        }
                    }, 300)
                }
                // 09.10.2026, просьба Сержа: «когда книга загрузилась, чтобы я
                // скринридером читал название книжки — а он заходит и молчит».
                // У книги ИЗ БИБЛИОТЕКИ название стоит в шапке и в имени окна с
                // первого кадра, поэтому озвучки при показе окна нет, а разбор
                // тяжёлого PDF занимает секунды — всё это время диктор молчит.
                // Говорим сами: готовность книги = имя панели и название вслух
                // ([View.announceForAccessibility] — тем же способом, каким окно
                // читалки объявляет фразу «Идёт подготовка книги…»). Ждём паузу,
                // чтобы объявление не легло на звук только что открытого окна.
                val titleForReady = docDisplayTitle()
                if (!titleForReady.isNullOrBlank()) {
                    binding.tvHeader.postDelayed({
                        // 29.10.2026, жалоба Сержа: «предупреждение про белорусский
                        // не успевает проговориться — его перебивает другое».
                        // Перебивало ИМЕННО НАЗВАНИЕ: оно говорится через 450 мс
                        // после готовности книги, а вопрос про язык к этому времени
                        // уже висит, и диктор обрывает вопрос. Пока вопрос не
                        // отвечен, название не говорим — скажем его после ответа
                        // ([startAfterLangAsk]).
                        if (langAskPending) {
                            titleAfterLangAsk = titleForReady
                            setReaderHeader(titleForReady, book?.author)
                            return@postDelayed
                        }
                        if (book != null && !isFinishing && !playing) {
                            Diag.log(this, "focus", "книга догрузилась — говорю название: «$titleForReady»")
                            setReaderHeader(titleForReady, book?.author)
                            binding.tvHeader.showStatus(titleForReady)
                        }
                    }, 450)
                }
                // Окно открытия закрыто: дальше goTo — только настоящие действия.
                openingWindow = false
            }
        }.start()
    }

    /** Начать чтение (если движок ещё не готов — он сам подождёт и повторит). */
    private fun maybeAutoStart() = ReaderEngine.maybeAutoStart()

    /** Надёжный старт чтения: логика (готовность синтеза, повторы) в движке. */
    private fun requestStart() = ReaderEngine.requestStart()

    /** Поднять медиа-сервис. Карточка рождается при ОТКРЫТИИ книги, в состоянии
     *  паузы (0.3.88, msg1840); [playing] — состояние ПЕРВОГО уведомления.
     *  Логика в движке (он же держит сервис при чтении без окна). */
    private fun ensureMediaService(playing: Boolean = true) = ReaderEngine.ensureMediaService(playing)

    /** После успешного открытия — обновить запись книги в библиотеке. */
    private fun registerOpen(doc: BookDocument) = ReaderEngine.registerOpen(doc)

    /** PDF ли открываем (по имени файла/дисплея) — для честной фразы долгой загрузки. */
    private fun looksLikePdf(uri: Uri): Boolean {
        val name = if (uri.scheme == "file") {
            uri.lastPathSegment ?: ""
        } else {
            queryDisplayName(uri) ?: uri.lastPathSegment ?: ""
        }
        return name.lowercase(Locale.ROOT).endsWith(".pdf")
    }

    private fun readBook(uri: Uri): BookDocument? {
        val name = if (uri.scheme == "file") {
            uri.lastPathSegment ?: "book"
        } else {
            queryDisplayName(uri) ?: uri.lastPathSegment ?: "book"
        }
        // PDF разбираем с диска (msg2619): читать большой файл в память целиком
        // нельзя — он разворачивался и валил приложение OOM ещё до разбора.
        if (name.lowercase(Locale.ROOT).endsWith(".pdf")) return readPdfDisk(uri)
        val bytes = openBytes(uri)
        if (bytes == null) {
            lastOpenWhy = "файл не прочитан: $lastReadError"
            return null
        }
        // Короткий блок в начале FB2 (титул, копирайт) пропускается всегда:
        // книга начинается с первой главы. Настройка убрана (msg4653).
        val doc = BookParser.parse(name, bytes)
        // Подробности для журнала: раньше и «файл не прочитан», и «разбор упал»
        // давали одну фразу, и по логу нельзя было понять, что именно случилось
        // (проверка 28.09.2026: не открывались две книги из чужого проводника).
        if (doc == null) {
            lastOpenWhy = "байт ${bytes.size}; строгий разбор FB2: ${BookParser.lastFb2Error ?: "не падал"}; " +
                "починка: ${BookParser.lastRepairNote ?: "не пробовали"}"
        }
        return doc
    }

    /** PDF с диска (msg2619): файл не читаем в память целиком. Для content:// —
     *  копируем поток во временный файл приложения; pdfbox грузит документ так,
     *  что распакованные потоки пишутся во временные файлы (scratch в cacheDir),
     *  а не в кучу. Исходный файл на полке не трогаем; временные файлы чистим
     *  после разбора — текст к этому моменту уже в главах. */
    private fun readPdfDisk(uri: Uri): BookDocument? {
        val scratch = File(cacheDir, "pdf_scratch").apply { mkdirs() }
        val src: File? = when {
            uri.scheme == "file" -> uri.path?.let { File(it) }
            else -> {
                val tmp = File(scratch, "book.pdf")
                val copied = contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                } != null
                if (copied) tmp else null
            }
        }
        if (src == null) return null
        return try {
            PdfParser.parse(src, scratch)
        } finally {
            // Оригинал (file://) не здесь — чистим только свои временные файлы.
            runCatching { scratch.listFiles()?.forEach { it.delete() } }
        }
    }

    private fun openBytes(uri: Uri): ByteArray? {
        if (uri.scheme == "file") {
            val p = uri.path ?: return null
            return try {
                java.io.File(p).readBytes()
            } catch (e: Exception) {
                lastReadError = "${e.javaClass.simpleName}: ${e.message}"
                null
            }
        }
        return try {
            val stream = contentResolver.openInputStream(uri)
            if (stream == null) {
                lastReadError = "провайдер не отдал поток"
                byRealPath(uri)
            } else {
                stream.use { it.readBytes() }
            }
        } catch (e: Exception) {
            // Так бывает у файлов, отданных своим проводником (например
            // com.mixplorer.silver.file): разрешения на такой адрес у нас нет.
            lastReadError = "${e.javaClass.simpleName}: ${e.message}"
            byRealPath(uri)
        }
    }

    /** Обходной путь для адресов своего проводника: Mixplorer отдаёт
     *  `content://com.mixplorer.silver.file/528!/один/1.fb2` — «528» это том, а
     *  дальше путь внутри него. Разрешения на такой адрес у нас нет, но с доступом
     *  ко всем файлам книга лежит на месте, и её можно прочитать напрямую.
     *  null — не наш случай или файла по пути нет. */
    private fun byRealPath(uri: Uri): ByteArray? = runCatching {
        if (!AllFiles.granted(this)) return@runCatching null
        val tail = uri.path?.substringAfter("!/", "")?.takeIf { it.isNotEmpty() }
            ?: return@runCatching null
        val root = AllFiles.primaryStorageDirectory(this)?.canonicalFile ?: return@runCatching null
        val file = File(root, tail).canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) return@runCatching null
        Diag.log(this, "activity", "книга прочитана по пути: ${file.absolutePath}")
        file.readBytes()
    }.getOrNull()

    /** msg6042: дозаполнить серию книги в записи полки. null — делать нечего:
     *  записи нет, она уже проверена (в том числе «проверено, серии нет»), формат
     *  серию не несёт или файл не прочитался. Иначе — готовая запись для upsert.
     *
     *  Читаем только начало файла: книга бывает в десятки мегабайт, а серия лежит
     *  в первых килобайтах. Усечённый архив разобрать нельзя — у книг в архиве
     *  серия появится от скана папки (там файл читается целиком). */
    private fun seriesFillFor(uri: Uri): BookRecord? = runCatching {
        val rec = BookStore.byUri(this, uri.toString()) ?: return@runCatching null
        if (rec.series != null) return@runCatching null
        if (!BookParser.canCarrySeries(rec.name)) return@runCatching null
        val max = BookParser.META_PREFIX
        val head = contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(max)
            var total = 0
            while (total < max) {
                val n = ins.read(buf, total, max - total)
                if (n < 0) break
                total += n
            }
            buf.copyOf(total)
        } ?: return@runCatching null
        val meta = BookParser.peekMeta(rec.name, head) ?: return@runCatching null
        rec.copy(series = meta.series ?: "", seriesNo = meta.seriesNo)
    }.getOrNull()

    /** Имя файла книги — ключ всего «книжного»: правил словаря для книги, её
     *  набора знаков реплики, записей синхронизации. У `content://` имя
     *  спрашиваем у провайдера (DISPLAY_NAME), а у `file://` провайдера нет
     *  вовсе: запрос не находит его и отдаёт null. До 30.09.2026 имя брали
     *  только у провайдера, поэтому у книг с путём (а таких на полке Сержа
     *  большинство) оно выходило ПУСТЫМ, и всё книжное молча не работало:
     *  «Убрать такие строки» отвечало «Книга не из библиотеки — правило убрать
     *  некуда» (жалоба 30.09.2026 «нажал — не убралось»), а уже сохранённое
     *  правило книги не применялось при чтении. Теперь порядок такой: запись
     *  полки (там имя файла точнее всего), затем провайдер, затем имя из адреса. */
    private fun bookNameOf(uri: Uri): String? =
        BookStore.byUri(this, uri.toString())?.name?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(uri)
            ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }

    private fun queryDisplayName(uri: Uri): String? {
        // Не контент — провайдера нет: у file:// запрос всё равно вернёт null,
        // а на части версий Android ещё и бросит исключение. Не спрашиваем зря.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        }
    }

    /** msg1119: полная запись позиции (prefs + запись книги). Логика в движке —
     *  ему сохранять место нужно и при чтении без окна. */
    private fun savePosition() = ReaderEngine.savePosition()

    /** Быстрая запись позиции в prefs (каждое предложение/переход). В движке. */
    private fun persistPosition() = ReaderEngine.persistPosition()

    /** Переключатель «читаю / дочитана». Действие живёт в ⋮-меню читалки
     *  (msg2375): экранной кнопки btnStatus больше нет. */
    private fun toggleStatus() {
        val u = currentUri ?: return
        val ex = BookStore.byUri(this, u) ?: return
        val next = if (ex.status == BookRecord.STATUS_FINISHED) {
            BookRecord.STATUS_READING
        } else {
            BookRecord.STATUS_FINISHED
        }
        BookStore.upsert(this, ex.copy(status = next))
        toast(getString(if (next == BookRecord.STATUS_FINISHED) R.string.status_finished else R.string.status_reading))
    }

    override fun onPause() {
        super.onPause()
        savePosition()
    }

    override fun onDestroy() {
        // msg6270: окно уходит — гасим свой распознаватель: микрофон не должен
        // остаться висеть за закрытой читалкой.
        endRecognition()
        // Ридер закрыт. Если голос ЗВУЧИТ — #38 шаг 2: чтение остаётся жить без
        // окна (движок держит книгу, плеер и медиа-сервис; управление дальше —
        // гарнитура, «волшебное касание», кнопка в шторке). Если книга на паузе —
        // msg4629: карточка в шторке остаётся (владелец слушает с неё: «пусть
        // висит, пока я не выйду сам»), движок держит книгу без звука. И только
        // если книги нет вовсе (или он сам вышел «Выходом») — как раньше: движок
        // гасит сессию, отдаёт фокус и глушит авто-продолжение (см.
        // ReaderEngine.close): медиа-кнопки не должны остаться у нас, а чтение не
        // должно «ожить» без окна.
        // msg5931: окно читалки уходит — «книга открыта» больше не верно (до
        // сброса active: применять решение можно только к живому окну).
        ReaderBars.bookClosed()
        if (active === this) active = null
        when {
            ReaderEngine.playing -> ReaderEngine.windowGoneWhilePlaying(this)
            ReaderEngine.keepCardWhenWindowGone() -> ReaderEngine.windowGoneWhilePaused(this)
            else -> ReaderEngine.close()
        }
        super.onDestroy()
    }

    // ---------------- Отображение текущей главы ----------------

    private fun loadChapter() {
        val bk = book ?: return
        // Лента собирается один раз на книгу: смена главы при чтении больше не
        // пересобирает список (раньше здесь submit() одной главы и убивал
        // прокрутку — начало книги было недостижимо, msg4288).
        if (adapterBook !== bk) {
            adapter.submitBook(bk.chapters)
            adapterBook = bk
            // 0.4.79: в журнал — какой лентой мы работаем. Вместе со строкой
            // «строки для главы N нет» это сразу показывает, разошлась лента с
            // книгой или просто коротка.
            Diag.log(
                this, "activity",
                "лента собрана по книге: глав ${bk.chapters.size}, строк ${adapter.rowCount}"
            )
        }
        val cur = bk.chapters.getOrNull(chapterIdx)?.sentences ?: emptyList()
        if (cur.isEmpty()) {
            adapter.clearCurrent()
            updatePosition()
            return
        }
        sentenceIdx = sentenceIdx.coerceIn(0, cur.lastIndex)
        // 30.10.2026: размер текста книги — из [BookFont] (он один на все книги).
        // Ставим при каждой загрузке главы: дёшево и всегда совпадает с настройкой.
        adapter.setFontSp(BookFont.sp(this))
        refreshSelectionMarkers()
        showCurrent()
    }

    private fun showCurrent() {
        val cur = book?.chapters?.getOrNull(chapterIdx)?.sentences ?: return
        if (cur.isEmpty()) return
        val idx = sentenceIdx.coerceIn(0, cur.lastIndex)
        // 29.10.2026: false — лента разошлась с книгой. Пишем в журнал (жалоба
        // «читает дальше, а подсветка не переключается» разбирается по этой
        // строке: видно, книга не нашлась в ленте или подсветку просто не
        // перерисовали).
        if (!adapter.setCurrent(chapterIdx, idx)) {
            Diag.log(
                this, "activity",
                "подсветка: строки для главы $chapterIdx, предл. $idx нет " +
                    "(в ленте глав ${adapter.chapterCount}, строк ${adapter.rowCount})"
            )
        }
        // 30.10.2026, просьба тестера: пока читает голос, экран НЕ прыгает на
        // каждую фразу. Читаемая фраза видна целиком — ленту не трогаем вовсе;
        // перестала помещаться (подсветка дошла до низа) — переворачиваем
        // страницу: фраза встаёт к верхнему краю, и подсветка снова идёт вниз.
        // На паузе поведение прежнее: пришли в другое место — оно наверху.
        if (!playing || !sentenceFullyVisible(chapterIdx, idx)) {
            scrollToSentence(chapterIdx, idx)
        }
        updatePosition()
    }

    /** Помещается ли предложение в экран целиком (30.10.2026). Нужно режиму
     *  «страница не прыгает»: пока фраза видна целиком, лента стоит на месте.
     *  Считаем по настоящей раскладке абзаца ([ParagraphView.sentenceTop]),
     *  края берём с полями ленты. */
    private fun sentenceFullyVisible(chapter: Int, sentence: Int): Boolean {
        val row = adapter.flatOf(chapter, sentence)
        if (row < 0) return false
        val v = layoutManager.findViewByPosition(row) as? ParagraphView ?: return false
        val first = adapter.firstInRow(row)
        if (first < 0) return false
        val top = v.top + v.sentenceTop(sentence - first)
        val bottom = v.top + v.sentenceBottom(sentence - first)
        if (top < 0 || bottom < 0) return false
        val above = binding.sentenceList.paddingTop
        val below = binding.sentenceList.height - binding.sentenceList.paddingBottom
        return top >= above && bottom <= below
    }

    /** Высота страницы: видимая часть ленты без полей. */
    private fun pageHeightPx(): Int {
        val list = binding.sentenceList
        return (list.height - list.paddingTop - list.paddingBottom).coerceAtLeast(0)
    }

    /** Страница перевернулась (палец или свайп диктора, см. [PageList]): верхняя
     *  строка новой страницы становится местом книги — тем же путём, что у
     *  прокрутки рукой ([applyScrollPlace]). Зовём сами, потому что мгновенный
     *  сдвиг не даёт смены состояния прокрутки, и слушатель ленты его не заметит:
     *  чтение осталось бы на прежнем месте, а на экране была бы другая страница. */
    private fun onPageFlipped(dir: Int) {
        Diag.log(this, "activity", "страница ${if (dir > 0) "вперёд" else "назад"}")
        binding.sentenceList.post {
            val top = layoutManager.findFirstVisibleItemPosition()
            if (top < 0) return@post
            pendingScrollTarget = scrollPlaceOf(top)
            applyScrollPlace()
        }
    }

    /** Прокрутить список к предложению: оно встаёт к ВЕРХНЕМУ краю ленты.
     *  Зовут явные переходы (глава, оглавление, закладка, поиск) и переворот
     *  страницы по ходу чтения. Держать фразу «по центру» больше нельзя:
     *  30.10.2026 настройку «сверху / по центру» убрали (просьба тестера —
     *  «чтобы меньше было путаницы»), а с ней ушла и причина, по которой текст
     *  подпрыгивал на каждой фразе. */
    private fun scrollToSentence(chapter: Int, sentence: Int) {
        val bk = book
        var row = adapter.flatOf(chapter, sentence)
        if (row < 0 && bk != null) {
            // 0.4.79: лента разошлась с книгой — жалоба Сергея «текст остаётся на
            // месте, а чтение уходит далеко» (по журналу: «строки для главы N
            // нет» на каждом переходе). Пересобираем ленту по ТЕКУЩЕЙ книге и
            // пробуем снова; сборку делаем один раз на книгу, чтобы не молотить
            // её на каждом шаге. В журнал пишем размеры: по ним видно, в чём
            // было расхождение.
            logScrollSkip(
                "строки для главы $chapter, предл. $sentence нет " +
                    "(в ленте глав ${adapter.chapterCount}, строк ${adapter.rowCount}, " +
                    "в книге глав ${bk.chapters.size}, у главы предложений " +
                    "${bk.chapters.getOrNull(chapter)?.sentences?.size ?: -1})"
            )
            if (ribbonHealedFor !== bk) {
                ribbonHealedFor = bk
                adapter.submitBook(bk.chapters)
                adapterBook = bk
                row = adapter.flatOf(chapter, sentence)
                Diag.log(
                    this, "activity",
                    "лента пересобрана по книге: строк ${adapter.rowCount}, " +
                        "строка для главы $chapter — $row"
                )
            }
            if (row < 0) return
        } else if (row < 0) {
            logScrollSkip("строки для главы $chapter, предл. $sentence нет (книги нет)")
            return
        }
        if (suppressScroll) {
            logScrollSkip("идёт своя прокрутка (suppressScroll)")
            return
        }
        // Портянка (msg4372): читатель увёл ленту и ещё не отпустил — за голосом
        // не подтягиваем, иначе лента вырывается у него из-под руки и уезжает
        // назад. Цель помним, на остановке прокрутки к ней вернёмся.
        // Кроме явного перехода ([jumping]): там лента едет к новому месту, а
        // прежняя цель руки уже не про него.
        if (pendingScrollTarget != null && !jumping) {
            logScrollSkip("висит цель руки (глава ${pendingScrollTarget?.first}, " +
                "предл. ${pendingScrollTarget?.second})")
            return
        }
        // 24.10.2026: галочки больше нет — прокрутка за чтением не выключается.
        // (Раньше здесь стоял выход по снятой галочке и строка в журнал.)
        markSelfScroll(row)
        layoutManager.scrollToPosition(row)
        logScrollDone(row, chapter, sentence)
        // msg6322: строка ленты — абзац, а абзац бывает выше экрана. Одной
        // прокрутки к нему мало: доводим до самого предложения, иначе читаемое
        // осталось бы под нижним краем.
        binding.sentenceList.post { alignSentence(row, sentence) }
    }

    /** 0.4.79: для какой книги лента уже пересобиралась по ходу чтения — чтобы
     *  чинить расхождение один раз, а не на каждом шаге. */
    private var ribbonHealedFor: BookDocument? = null

    /** 0.4.78: почему лента НЕ поехала за чтением. Без этой строки по журналу
     *  не видно, кто виноват: галочка, чужая цель руки или строка не нашлась.
     *  Жалоба Сергея 24.09.2026: «текст остаётся на месте, а чтение листается
     *  вперёд и уходит далеко». Повторы одного повода не спамим. */
    private var lastScrollSkipAt = 0L
    private var lastScrollSkipReason: String? = null

    private fun logScrollSkip(reason: String) {
        val now = SystemClock.uptimeMillis()
        if (reason == lastScrollSkipReason && now - lastScrollSkipAt < 3000) return
        lastScrollSkipReason = reason
        lastScrollSkipAt = now
        Diag.log(this, "activity", "лента не едет за чтением: $reason")
    }

    /** Лента поехала за чтением — тоже в журнал (реже раза в 3 с): по паре этих
     *  строк видно, доводит ли прокрутка до нужного места. */
    private var lastScrollDoneAt = 0L

    private fun logScrollDone(row: Int, chapter: Int, sentence: Int) {
        val now = SystemClock.uptimeMillis()
        if (now - lastScrollDoneAt < 3000) return
        lastScrollDoneAt = now
        Diag.log(
            this, "activity",
            "лента едет за чтением: строка $row (глава $chapter, предл. $sentence), " +
                "видимая верхняя ${layoutManager.findFirstVisibleItemPosition()}"
        )
    }

    /** msg6416: заказали прокрутку к строке [row]. Прежнюю цель руки снимаем —
     *  она про место, от которого мы уходим. */
    private fun markSelfScroll(row: Int) {
        pendingScrollTarget = null
        scrollRequestRow = row
        scrollRequestUntil = SystemClock.uptimeMillis() + SELF_SCROLL_MS
    }

    /** Продлить срок заказа: [alignSentence] доводит ленту вторым движением. */
    private fun extendSelfScroll() {
        scrollRequestUntil = SystemClock.uptimeMillis() + SELF_SCROLL_MS
    }

    /** Идёт наша прокрутка: заказ выдан, а заказанная строка ещё не встала
     *  наверх. Как только встала — заказ закрыт, и лента снова слушается руки
     *  ([noteScrollTarget] и [applyScrollPlace] снова работают как раньше).
     *  Срок — страховка: не встала за [SELF_SCROLL_MS] (строку не разложило,
     *  лента у конца книги) — заказ забываем, иначе чтение места замерло бы. */
    private fun selfScrolling(): Boolean {
        val want = scrollRequestRow
        if (want < 0) return false
        if (layoutManager.findFirstVisibleItemPosition() == want) {
            scrollRequestRow = -1
            return false
        }
        if (SystemClock.uptimeMillis() > scrollRequestUntil) {
            scrollRequestRow = -1
            return false
        }
        return true
    }

    /** Поставить предложение абзаца к верхнему краю ленты. Строка уже на экране
     *  (её выставил scrollToPosition), остаётся отсчитать смещение предложения
     *  внутри абзаца. Список короткий — дальше доедет сам, scrollBy обрежется. */
    private fun alignSentence(row: Int, sentence: Int, retry: Boolean = true) {
        if (suppressScroll) return
        // 24.10.2026: прокрутка за чтением больше не выключается галочкой.
        val first = adapter.firstInRow(row)
        if (first < 0) return
        val v = layoutManager.findViewByPosition(row) as? ParagraphView
        if (v == null) {
            // Строка ещё не разложена: прокрутка только заказана, раскладка идёт
            // следующим проходом. Один раз пробуем ещё — иначе на открытии книги
            // абзац встал бы верхом, а читаемое предложение осталось под краем.
            extendSelfScroll()
            if (retry) binding.sentenceList.postDelayed({ alignSentence(row, sentence, false) }, 80)
            return
        }
        val top = v.sentenceTop(sentence - first)
        if (top < 0) return
        extendSelfScroll()
        // 30.10.2026: настройки «сверху / по центру» больше нет — предложение
        // встаёт к верхнему краю ленты, отступа нет. Держать его по центру
        // значило двигать текст на каждой фразе (жалоба тестера: «текст
        // постоянно прыгает»).
        binding.sentenceList.scrollBy(0, v.top + top)
    }

    /** Портянка (msg4330): читатель доехал рукой до места — оно и есть место
     *  книги. Прокрутка списка раньше была «посмотреть»: слайдер, «Глава N из M»
     *  и процент стояли на месте чтения, а рука уезжала отдельно, и книга
     *  запоминала не то, что на экране. Теперь на остановке прокрутки верхняя
     *  строка ленты становится новым местом.
     *
     *  Три условия, чтобы не мешать: голос молчит (иначе чтение прыгало бы за
     *  пальцем), палец не на слайдере, и прежнее место уже уехало с экрана —
     *  докрутка вокруг читаемого предложения и наша же авто-прокрутка за
     *  голосом места не меняют. */
    private fun applyScrollPlace() {
        val bk = book ?: return
        // msg4377: смена места приходит с задержкой 300 мс после остановки
        // чтения — если читатель в этот момент уже вышел из книги, место
        // двигать поздно: сохранение при выходе прошло, и полка разошлась бы
        // с книгой.
        if (isFinishing || isDestroyed) return
        // Цель копится в onScrolled; её нет — лента стоит на читаемом, брать нечего.
        val target = pendingScrollTarget
        pendingScrollTarget = null
        if (target == null) return
        // 24.10.2026: место по прокрутке работает всегда (галочки больше нет).
        if (scrubbing) return
        if (bk.chapters.getOrNull(target.first)?.sentences.isNullOrEmpty()) return
        // msg6416: в журнал — куда лента ушла и читает ли голос в этот момент.
        // По этой строке видно, кто двинул место: рука читателя или наш переход.
        Diag.log(
            this, "activity",
            "цель с ленты: глава ${target.first}, предл. ${target.second}; " +
                "чтение ${if (playing) "идёт" else "стоит"}"
        )
        if (playing) {
            // Вариант А (msg4372): чтение идёт, читатель отпустил прокрутку —
            // голос переезжает на верхнюю строку и читает дальше с неё. Галочка
            // выключена — во время чтения лента остаётся только «посмотреть».
            // 24.10.2026: переезд голоса по прокрутке работает всегда.
            goTo(target.first, target.second)
            Diag.log(
                this, "activity",
                "скачок чтения по прокрутке: глава ${target.first}, предл. ${target.second}"
            )
            return
        }
        val sameChapter = target.first == chapterIdx
        if (!ReaderEngine.placeFromScroll(target.first, target.second)) return
        suppressScroll = true
        if (sameChapter) onMovedInChapter(sentenceIdx) else onChapterLoaded()
        suppressScroll = false
        Diag.log(this, "activity", "место по прокрутке: глава $chapterIdx, предл. $sentenceIdx")
    }

    /** Место книги по верхней СТРОКЕ ленты (msg6322). Строка ленты — абзац, и он
     *  бывает выше экрана: тогда верх абзаца уехал вверх, а читатель смотрит в
     *  его середину. Спрашиваем у абзаца, какое предложение стоит на верхнем краю
     *  экрана, — иначе место книги откатывалось бы к началу абзаца на целый экран. */
    private fun scrollPlaceOf(row: Int): Pair<Int, Int>? {
        val p = adapter.placeOf(row) ?: return null
        val first = adapter.firstInRow(row)
        val v = layoutManager.findViewByPosition(row) as? ParagraphView ?: return p
        if (first < 0) return p
        val i = v.sentenceAtHeight(-v.top.toFloat())
        if (i < 0) return p
        return p.first to (first + i)
    }

    /** Обстановка ленты для журнала: какие строки РАЗЛОЖЕНЫ (не только видны) и
     *  какие видны. Нужна в строке о переносе фокуса: по ней видно, где стоял
     *  обход диктора, когда фокус уехал на кнопку (29.09.2026). */
    private fun ribbonState(): String {
        var first = -1
        var last = -1
        for (i in 0 until layoutManager.childCount) {
            val child = layoutManager.getChildAt(i) ?: continue
            val pos = layoutManager.getPosition(child)
            if (pos < 0) continue
            if (first < 0 || pos < first) first = pos
            if (pos > last) last = pos
        }
        return "разложено $first…$last, видно " +
            "${layoutManager.findFirstVisibleItemPosition()}…" +
            "${layoutManager.findLastVisibleItemPosition()} из ${adapter.itemCount}"
    }

    /** Показать предложение, на которое встал диктор (29.09.2026).
     *
     *  Просьба Сержа: «при достижении нижней границы текста прокручивал экран с
     *  текстом, потому что иногда прокручивает, а иногда нет». Диктор, встав на
     *  узел предложения, просит показать его на экране — ACTION_SHOW_ON_SCREEN
     *  (см. [ParagraphView.onSentenceShow]). Узел виртуальный, «настоящего»
     *  представления у предложения нет, поэтому платформа строку не двигает:
     *  прокрутку заказываем сами и только тогда, когда предложение видно не
     *  целиком.
     *
     *  Прокрутка считается УХОДОМ ПО ТЕКСТУ, как рука читателя: верхняя строка
     *  экрана становится новым местом книги (решение Сержа 29.09.2026: «хочу
     *  наоборот» — место чтения должно переезжать за обходом строк диктором).
     *  Поэтому [markSelfScroll] здесь НЕ зовём: он как раз запрещает цели с ленты
     *  менять место. Наша собственная авто-прокрутка за голосом по-прежнему
     *  помечена и место не трогает. */
    private fun showSentenceForA11y(chapter: Int, sentence: Int) {
        val bk = book ?: return
        if (chapter !in bk.chapters.indices) return
        if (suppressScroll) return logShowSkip(-1, "идёт своя прокрутка")
        val row = adapter.flatOf(chapter, sentence)
        if (row < 0) return logShowSkip(-1, "строки для этого предложения нет")
        val v = layoutManager.findViewByPosition(row) as? ParagraphView
        if (v == null) {
            // Строка ещё не разложена (переход далеко вперёд) — сначала к строке,
            // предложение внутри покажет доводка.
            Diag.log(
                this, "a11y",
                "диктор просит показать предложение главы $chapter, предл. $sentence: " +
                    "строки $row на экране нет — прокручиваю к строке"
            )
            layoutManager.scrollToPosition(row)
            binding.sentenceList.post { alignSentence(row, sentence) }
            return
        }
        val first = adapter.firstInRow(row)
        if (first < 0) return logShowSkip(row, "это строка-заголовок главы")
        val top = v.top + v.sentenceTop(sentence - first)
        val bottom = v.top + v.sentenceBottom(sentence - first)
        if (top < 0 || bottom < 0) return logShowSkip(row, "не знаю места предложения в абзаце")
        val above = binding.sentenceList.paddingTop
        val below = binding.sentenceList.height - binding.sentenceList.paddingBottom
        // 13.12.2026: подкручиваем ТОЛЬКО если предложение целиком за пределами
        // ленты. Обычный обход ведёт диктор и просит прокрутку сам — маленькими
        // шагами (PageList). Наша подкрутка «с запасом» снова включала качание:
        // фокус → наш сдвиг → диктор просит ещё.
        val edge = dp2px(24f)
        if (top >= above && bottom <= below) {
            return logShowSkip(row, "предложение и так в ленте целиком")
        }
        val delta = if (top < above) top - above - edge else bottom - below + edge
        Diag.log(
            this, "a11y",
            "диктор встал на предложение главы $chapter, предл. $sentence " +
                "(строка $row): показываю, сдвиг $delta"
        )
        binding.sentenceList.scrollBy(0, delta)
    }

    /** Почему предложение диктора не подкрутили — в журнал (29.09.2026). Жалоба
     *  Сержа: «иногда прокручивает, а иногда нет». Пишем по разу на повод и с
     *  обстановкой ленты: по строке видно и причину, и сколько строк вообще
     *  разложено (это же и проверка запаса строк за краем экрана). */
    private val showSkipsLogged = HashSet<String>()

    private fun logShowSkip(row: Int, why: String) {
        if (!showSkipsLogged.add(why)) return
        Diag.log(
            this, "a11y",
            "предложение диктора не подкручиваю (строка $row): $why; " +
                "разложено строк ${binding.sentenceList.childCount}, " +
                "видно ${layoutManager.findFirstVisibleItemPosition()}…" +
                "${layoutManager.findLastVisibleItemPosition()} из ${adapter.itemCount}"
        )
    }

    /** Пока читатель ведёт ленту рукой, помним верхнюю строку — она станет новым
     *  местом (msg4372). Наша авто-прокрутка за голосом цель не ставит: при ней
     *  читаемое предложение остаётся на экране, а условие — оно уехало вниз. */
    private fun noteScrollTarget() {
        if (book == null || scrubbing) return
        // msg6416: лента едет за читаемым (переход по главе, оглавление, закладка,
        // возобновление чтения) — это не рука читателя, цель ставить нечего.
        if (selfScrolling()) return
        // 24.10.2026: место по прокрутке работает всегда (галочки больше нет).
        val top = layoutManager.findFirstVisibleItemPosition()
        if (top < 0) return
        val p = scrollPlaceOf(top) ?: return
        val curRow = adapter.flatOf(chapterIdx, sentenceIdx)
        // Читаемое предложение снова на экране — читатель вернулся к своему
        // месту, менять нечего: прежнюю цель забываем.
        if (p.first == chapterIdx && p.second == sentenceIdx ||
            curRow >= top && curRow <= layoutManager.findLastVisibleItemPosition()
        ) {
            pendingScrollTarget = null
            return
        }
        pendingScrollTarget = p
        logHandTarget(p)
    }

    /** 0.4.78: записали цель руки — в журнал. По этой строке видно, не наша ли
     *  собственная докрутка записалась как рука читателя: тогда лента перестаёт
     *  ехать за чтением, и текст отстаёт (жалоба Сергея 24.09.2026). */
    private var lastHandTargetAt = 0L

    private fun logHandTarget(p: Pair<Int, Int>) {
        val now = SystemClock.uptimeMillis()
        if (now - lastHandTargetAt < 3000) return
        lastHandTargetAt = now
        Diag.log(
            this, "activity",
            "цель руки записана: глава ${p.first}, предл. ${p.second}; " +
                "чтение ${if (playing) "идёт" else "стоит"}, " +
                "верхняя строка ${layoutManager.findFirstVisibleItemPosition()}"
        )
    }

    /** Щипок по тексту книги (30.10.2026, просьба тестера): развёл пальцы —
     *  текст крупнее, свёл — мельче. Меняется то же число, что и у ползунка
     *  «Размер шрифта книги» в настройках ([BookFont]), то есть одна ручка на
     *  книгу, а не две.
     *
     *  Говорим так: пока щиплешь — коротко («18»), отпустил — «шрифт 24».
     *  Речь придерживаем: на каждый шаг щипка диктор не поспел бы и захлебнулся,
     *  поэтому по ходу — не чаще раза в [FONT_ANNOUNCE_MS].
     *
     *  Двумя пальцами управляет и скринридер: если жест забрал он, размер
     *  меняют ползунком в настройках — это то же самое число. */
    private fun installPinch() {
        fontPinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            /** Размер на начало щипка и расстояние между пальцами тогда же:
             *  множитель считаем от НАЧАЛА, иначе он копился бы по шагам. */
            private var base = BookFont.DEFAULT
            private var startSpan = 0f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                base = BookFont.sp(this@MainActivity)
                startSpan = detector.currentSpan
                pinchedInGesture = true
                return startSpan > 0f
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (startSpan <= 0f) return false
                val want = BookFont.snap(base * (detector.currentSpan / startSpan))
                if (want == BookFont.sp(this@MainActivity)) return true
                BookFont.set(this@MainActivity, want)
                applyBookFontSize()
                announceFontSize(want, final = false)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                startSpan = 0f
                val sp = BookFont.sp(this@MainActivity)
                Diag.log(this@MainActivity, "activity", "щипок: размер шрифта книги $sp sp")
                announceFontSize(sp, final = true)
            }
        })
    }

    /** Сказать размер шрифта для диктора: по ходу щипка — коротко и не чаще
     *  [FONT_ANNOUNCE_MS], после отпускания — полной фразой, а на краю шкалы
     *  словами («крупнее некуда»), иначе непонятно, дошёл ты до края или жест
     *  не сработал. */
    private fun announceFontSize(sp: Int, final: Boolean) {
        if (!final) {
            val now = SystemClock.uptimeMillis()
            if (now - lastFontAnnounceAt < FONT_ANNOUNCE_MS) return
            lastFontAnnounceAt = now
            binding.sentenceList.showStatus(sp.toString())
            return
        }
        lastFontAnnounceAt = 0L
        binding.sentenceList.showStatus(
            when (sp) {
                BookFont.MIN -> getString(R.string.book_font_min)
                BookFont.MAX -> getString(R.string.book_font_max)
                else -> getString(R.string.book_font_spoken, sp)
            }
        )
    }

    /** Поставить книге размер из [BookFont] и удержать место (30.10.2026).
     *  Лента перерисовывается (строки стали другой высоты), поэтому читаемое
     *  предложение ставим наверх — иначе после смены размера человек окажется
     *  непонятно где. Зовут щипок и ползунок в настройках. */
    fun applyBookFontSize() {
        val sp = BookFont.sp(this)
        if (adapter.fontSp == sp) return
        adapter.setFontSp(sp)
        if (book != null) {
            binding.sentenceList.post { scrollToSentence(chapterIdx, sentenceIdx) }
        }
    }

    /** Перекрасить подсветку читаемой фразы (30.10.2026): цвет выбирают в
     *  настройках → «Внешний вид». Лента перечитывает абзацы, а место чтения и
     *  звук не двигаются. */
    fun repaintHighlight() {
        if (book == null) return
        adapter.refreshHighlight()
    }

    /** Вид кнопок окна книги (30.10.2026, жалоба Сержа: «кнопки внизу белого
     *  цвета, ночью бьют по глазам»). Что красить — решает [BtnColor]; «как
     *  сейчас» возвращает ровно прежний вид, поэтому исходные цвета запоминаем
     *  при первом применении, в этом же окне (при смене темы окно пересоздаётся,
     *  и запоминание происходит заново с цветами новой темы).
     *
     *  Красим ВСЕ кнопки окна, а не перечень вручную (замечание Сержа того же
     *  дня: «быстрее, медленнее, главы так и остались белыми»): перечень
     *  разошёлся бы с разметкой на первой же новой кнопке. */
    fun applyButtonColors() {
        val found = ArrayList<MaterialButton>()
        collectButtons(binding.root, found)
        if (found.isEmpty()) return
        val bg = BtnColor.bg(this)
        val fg = BtnColor.fg(this)
        val strokePx = BtnColor.strokePx(this)
        val strokeColor = BtnColor.stroke(this)
        for (b in found) {
            // Прежний вид запоминаем ровно один раз на кнопку — до того, как её
            // тронули мы. Так «как сейчас» возвращает исходное, а кнопка,
            // появившаяся позже (панель, обновление разметки), тоже попадёт в
            // список со своим исходным видом.
            val look = btnLooks.getOrPut(b) {
                BottomLook(b.backgroundTintList, b.currentTextColor, b.iconTint, b.strokeWidth, b.strokeColor)
            }
            if (bg == 0 || fg == 0) {
                b.backgroundTintList = look.tint
                b.setTextColor(look.text)
                b.iconTint = look.iconTint
                b.strokeWidth = look.strokeWidth
                b.strokeColor = look.strokeColor
            } else {
                b.backgroundTintList = ColorStateList.valueOf(bg)
                b.setTextColor(fg)
                b.iconTint = ColorStateList.valueOf(fg)
                // Контур — иначе тёмная кнопка пропадает на тёмной странице.
                b.strokeWidth = strokePx
                if (strokePx > 0) b.strokeColor = ColorStateList.valueOf(strokeColor)
            }
        }
    }

    /** Все кнопки окна книги — и нижний ряд, и «быстрее/медленнее», и главы, и
     *  панели, включая скрытые (они всплывут уже своего цвета). */
    private fun collectButtons(v: View, out: MutableList<MaterialButton>) {
        if (v is MaterialButton) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectButtons(v.getChildAt(i), out)
        }
    }

    /** Как выглядела кнопка до нашей покраски. */
    private class BottomLook(
        val tint: ColorStateList?,
        val text: Int,
        val iconTint: ColorStateList?,
        val strokeWidth: Int,
        val strokeColor: ColorStateList?,
    )

    private val btnLooks = HashMap<MaterialButton, BottomLook>()

    /** Настраиваемые свайпы влево/вправо по тексту (#77). Без TalkBack жест —
     *  одним пальцем; с включённым TalkBack один палец он забирает себе, поэтому
     *  свайпать нужно двумя пальцами (их скринридер не трогает). И то, и другое
     *  приводит к ОДНОЙ назначенной функции на направление. Что делает свайп,
     *  выбирается в Настройках → «Жесты». Двухпальцевые вверх/вниз остаются
     *  прокруткой списка — их не перехватываем. */
    // Подсказка линта про performClick отключена намеренно: этот слушатель
    // возвращает false для всех событий, кроме признанного листания страницы,
    // поэтому касание уходит ленте и её строкам, а нажатие происходит штатно.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun installSwipe() {
        var velocityTracker: VelocityTracker? = null
        binding.sentenceList.doOnAttach { list ->
            list.doOnDetach {
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        var downX = 0f
        var downY = 0f
        var multi = false
        /** 30.10.2026: жест пошёл ВЕРТИКАЛЬНО — значит это страница, а не свайп.
         *  Дальше касание ведём сами и ленте не отдаём: она не должна тянуться
         *  за пальцем. */
        var pageDrag = false
        // Порог, после которого жест считается вертикальным, — как у платформы
        // (чуть больше касания, чтобы дрожь пальца не листала страницы).
        val pageSlop = (12 * resources.displayMetrics.density).toInt()
        binding.sentenceList.setOnTouchListener { _, e ->
            // 30.10.2026: сначала щипок по тексту (см. [installPinch]) — он
            // смотрит на два пальца, а жест одним касанием разбирается ниже.
            if (::fontPinch.isInitialized) fontPinch.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    multi = false
                    pageDrag = false
                    pinchedInGesture = false
                    gestureDown = e.downTime
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(e) }
                    false
                }
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (e.pointerCount >= 2) multi = true
                    // 30.10.2026 (просьба тестера): текст листается СТРАНИЦАМИ.
                    // Жест вверх-вниз забираем себе сразу, как только он пошёл по
                    // вертикали, и держим до отпускания: короткий мах и длинный
                    // мах дают ровно одну страницу, как в бумажной книге. Горизонт
                    // не трогаем — там свайпы по «Жестам».
                    if (!pageDrag && !pinchedInGesture) {
                        val ddx = e.x - downX
                        val ddy = e.y - downY
                        if (abs(ddy) > pageSlop && abs(ddy) > abs(ddx)) pageDrag = true
                    }
                    if (pageDrag) {
                        // Ленте событие не отдаём (true) — значит и «лента ехала в
                        // этом же касании» не запишется: это не прокрутка, а страница.
                        true
                    } else {
                        // Лента поехала под пальцем — запоминаем, в каком касании.
                        if (e.actionMasked == MotionEvent.ACTION_MOVE &&
                            binding.sentenceList.scrollState == RecyclerView.SCROLL_STATE_DRAGGING
                        ) {
                            scrollDragDown = e.downTime
                        }
                        velocityTracker?.addMovement(e)
                        false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val wasPage = pageDrag
                    pageDrag = false
                    if (wasPage) {
                        // Щипок в этом же касании — страницу не листаем: пальцы
                        // разъезжались, а не листали. Палец вверх — страница
                        // вперёд, вниз — назад.
                        if (!pinchedInGesture) {
                            binding.sentenceList.flip(if (e.y < downY) 1 else -1)
                        }
                        velocityTracker?.recycle()
                        velocityTracker = null
                        true
                    } else {
                        val tracker = velocityTracker ?: return@setOnTouchListener false
                        tracker.addMovement(e)
                        tracker.computeCurrentVelocity(1000)
                        val vx = tracker.xVelocity
                        val vy = tracker.yVelocity
                        tracker.recycle()
                        velocityTracker = null
                        val dx = e.x - downX
                        val dy = e.y - downY
                        // Горизонтальный быстрый свайп. Одним пальцем — только когда
                        // экранный диктор выключен (включённый сам забирает одиночные
                        // свайпы, и до нас они не дойдут как полноценный жест).
                        //
                        // 09.10.2026: свайп не считается, если лента ехала В ЭТОМ ЖЕ
                        // касании. Жалоба Сержа «крутил ленту, и начал читать со слова
                        // „Чокнулись“» (23:51:23.703): рука листала ленту, но у пальцев
                        // набралась и горизонтальная скорость — жест ушёл как «свайп
                        // влево». И наоборот: сравнивать со ВРЕМЕНЕМ нельзя — лента
                        // доезжает сама после наших переходов, и настоящие свайпы по
                        // главам отбрасывались (жалоба «свайпами не ходит вправо-влево
                        // по главам»). Поэтому смотрим на КАСАНИЕ: то же самое — не
                        // свайп, новое — свайп.
                        val afterScroll = scrollDragDown != 0L && scrollDragDown == lastScrollDragDown &&
                            gestureDown == lastScrollDragDown
                        val singleOk = !screenReaderOn()
                        val horiz = abs(dx) > 60 && abs(dx) > abs(dy) && abs(vx) > 300
                        // 30.10.2026: касание с щипком свайпом не считаем — пальцы
                        // разъезжаются в стороны, и «скорость» вправо набирается сама.
                        if (horiz && !afterScroll && (multi || singleOk) && !pinchedInGesture) {
                            Diag.log(
                                this, "activity",
                                "свайп ${if (vx < 0) "влево" else "вправо"}: dx=${dx.toInt()} " +
                                    "dy=${dy.toInt()} vx=${vx.toInt()} vy=${vy.toInt()} пальцев " +
                                    "${e.pointerCount}${if (multi) " (двумя)" else ""}",
                            )
                            fireSwipe(if (vx < 0) -1 else +1)
                            true
                        } else {
                            // Почему жест не сработал — в журнал: без этого не отличить
                            // «свайп не дошёл» от «дошёл, но не признан свайпом».
                            Diag.log(
                                this, "activity",
                                "жест не свайп: dx=${dx.toInt()} dy=${dy.toInt()} " +
                                    "vx=${vx.toInt()} vy=${vy.toInt()} пальцев ${e.pointerCount}, " +
                                    "лента ехала в этом же касании=$afterScroll",
                            )
                            false
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    pageDrag = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                    false
                }
                else -> false
            }
        }
    }

    /** Включён ли экранный диктор TalkBack: тогда одиночные свайпы — его, и
     *  нашим жестом считаем только двухпальцевые. */
    private fun screenReaderOn(): Boolean {
        val am = getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            ?: return false
        val talkback = "com.google.android.marvin.talkback"
        return am.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_SPOKEN
        ).any { it.resolveInfo?.serviceInfo?.packageName == talkback }
    }

    /** Свайп влево (-1) / вправо (+1): вызывает действие, назначенное на это
     *  направление в Настройках → «Жесты». */
    private fun fireSwipe(dir: Int) {
        if (book == null) return
        val key = if (dir < 0) KEY_GESTURE_LEFT else KEY_GESTURE_RIGHT
        // msg5220: по умолчанию свайп ходит по всем заголовкам — как ходил
        // раньше (прежний режим по умолчанию был «по всем заголовкам»).
        val def = if (dir < 0) G_PREV_HEADER else G_NEXT_HEADER
        val act = prefs.getString(key, def) ?: def
        // msg6416: в журнал — что именно назначено на свайп. Без этого по логу
        // не отличить «читатель листает главы» от «лента сама уехала».
        Diag.log(this, "activity", "свайп ${if (dir < 0) "влево" else "вправо"}: действие $act")
        runGestureAction(act)
    }

    /** Выполнить действие свайпа по его id (см. [GESTURE_ACTIONS]). */
    private fun runGestureAction(act: String) {
        if (book == null) return
        when (act) {
            // 28.09.2026 (просьба Сержа): при прыжке называем ТИП того, на что
            // встали — «Абзац», «Заголовок», «Разделитель». Для ПРЕДЛОЖЕНИЙ слова
            // нет нарочно: при листании по одному предложению «Предложение,
            // предложение…» только болтало бы, а по строке места и так видно, что
            // сдвинулись на единицу. Объявляется только на паузе (см.
            // jumpAndAnnounce) — во время чтения диктор молчит.
            G_PREV_SENT -> jumpAndAnnounce { moveBySentence(-1) }
            G_NEXT_SENT -> jumpAndAnnounce { moveBySentence(+1) }
            // msg5234: прыжок — сразу N предложений в сторону; число у каждого
            // направления своё (две строки в «Управлении»).
            G_PREV_SENT_N -> jumpAndAnnounce {
                moveBySentences(-1, jumpCount(prefs, forward = false))
            }
            G_NEXT_SENT_N -> jumpAndAnnounce {
                moveBySentences(+1, jumpCount(prefs, forward = true))
            }
            G_PREV_PARA -> jumpAndAnnounce(kindIfLineNames(R.string.a11y_para_word)) {
                moveByParagraph(-1)
            }
            G_NEXT_PARA -> jumpAndAnnounce(kindIfLineNames(R.string.a11y_para_word)) {
                moveByParagraph(+1)
            }
            G_PREV_CH -> jumpAndAnnounce(withTitle = true) { moveByChapter(-1, CH_NAV_CHAPTERS) }
            G_NEXT_CH -> jumpAndAnnounce(withTitle = true) { moveByChapter(+1, CH_NAV_CHAPTERS) }
            G_PREV_MAJOR -> jumpAndAnnounce(R.string.a11y_heading_word, withTitle = true) {
                moveByChapter(-1, CH_NAV_MAJOR)
            }
            G_NEXT_MAJOR -> jumpAndAnnounce(R.string.a11y_heading_word, withTitle = true) {
                moveByChapter(+1, CH_NAV_MAJOR)
            }
            G_PREV_HEADER -> jumpAndAnnounce(R.string.a11y_heading_word, withTitle = true) {
                moveByChapter(-1, CH_NAV_ALL)
            }
            G_NEXT_HEADER -> jumpAndAnnounce(R.string.a11y_heading_word, withTitle = true) {
                moveByChapter(+1, CH_NAV_ALL)
            }
            // 26.09.2026: шаг по разделителям («* * *») — для сборников, где глав
            // в файле нет, а границы между вещами помечены только звёздочками.
            // Слово «Разделитель» в объявлении говорит, что жест сработал.
            G_PREV_SUB -> jumpAndAnnounce(kindIfLineNames(R.string.a11y_separator)) {
                moveBySeparator(-1)
            }
            G_NEXT_SUB -> jumpAndAnnounce(kindIfLineNames(R.string.a11y_separator)) {
                moveBySeparator(+1)
            }
            // msg2547: свайп можно назначить на «Ничего не делать» — просто игнорируем.
            G_NONE -> {}
            G_PLAY -> togglePlay()
            G_PAUSE -> if (playing) pausePlayback(keepFocus = true)
            G_REPEAT -> startSpeakingCurrent()
            // «Сообщить место в книге» — это прямой вопрос «где я», а не листание:
            // здесь номер предложения уместен и шумом не считается.
            G_POSITION -> announcePosition(withSentence = true)
            G_SPEED_UP -> nudgeSpeed(up = true)
            G_SPEED_DOWN -> nudgeSpeed(up = false)
            G_TOC -> showTocDialog()
            G_BOOKMARKS -> onBookmarkClick()
            G_ADD_BM -> onBookmarkLongClick()
        }
    }

    /** Переход по жесту: если чтение не шло, озвучить, куда встали (при паузе
     *  свайп иначе «молчит», и не видно, сработал ли он). Если чтение шло —
     *  [goTo] сам продолжит его с новой позиции. */
    private inline fun jumpAndAnnounce(
        kindRes: Int? = null,
        withTitle: Boolean = false,
        move: () -> Unit,
    ) {
        move()
        // Объявляем ТОЛЬКО если после прыжка книга молчит. Если чтение шло и
        // продолжилось — молчим: голос диктора поверх синтезатора и был бы тем
        // самым шумом, которого Серж опасается. Если прыжок сам завёл чтение
        // (настройка «начинать чтение после прыжка»), тоже молчим — книжка
        // скажет о своём месте сама.
        if (!playing) announcePosition(kindRes, withTitle)
    }

    // ---------------- Навигация ----------------

    private fun moveBySentence(delta: Int) {
        val bk = book ?: return
        // 05.10.2026 (жалоба Сержа «фраза повторяется, когда листаю», журнал
        // 20:27). Фраза склеена из нескольких предложений ([ReaderEngine.chunkSpan],
        // до четырёх), а кнопки «След.» и «Пред.» шагают по ОДНОМУ — поэтому шаг
        // вперёд вставал в СЕРЕДИНУ звучащей фразы, и уже услышанное звучало
        // снова. Пока фраза звучит, идём ЗА ЕЁ КОНЕЦ.
        // ВАЖНО: правило нужно в ДВУХ шагах — здесь и в [moveBySentences]
        // («Прыжок» и «Вперёд на N»): в 240 я поправил только второй, и повтор
        // остался, потому что «След.» ходит сюда.
        val step = if (delta > 0) ReaderEngine.playingPhraseUnits().coerceAtLeast(1) else 1
        val base = if (delta < 0) backBase(bk) else chapterIdx to sentenceIdx
        var ch = base.first
        var s = base.second
        var left = step
        var moved = false
        while (left > 0) {
            val ns = s + delta
            if (ns < 0) {
                if (ch <= 0) break
                ch--
                s = bk.chapters[ch].sentences.size - 1
            } else if (ns >= bk.chapters[ch].sentences.size) {
                if (ch + 1 >= bk.chapters.size) break
                ch++
                s = 0
            } else {
                s = ns
            }
            moved = true
            left--
        }
        if (!moved) return
        goTo(ch, s)
        if (delta < 0) rememberBackStep(ch, s)
        startAfterStep()
    }

    /** Шаг по книге сделан — читаем с нового места, если чтение стояло и это
     *  включено ([KEY_NAV_PLAY], 0.4.74). То же правило, что у двойного тапа по
     *  предложению ([KEY_TAP_TO_PLAY]) и у выбора главы в оглавлении
     *  ([KEY_TOC_PLAY]); здесь оно на все шаги: кнопки и свайпы «глава»,
     *  «абзац», «предложение», «Прыжок». Просьба Сергея: раньше эти шаги на
     *  паузе молчали, и было не понять, сработал ли переход. */
    private fun startAfterStep() {
        if (!playing && prefs.getBoolean(KEY_NAV_PLAY, true)) requestStart()
    }

    /** Прыжок (msg5234): шаг сразу на [count] предложений в сторону [delta] — по
     *  книге целиком, сквозь главы, ровно тем же правилом, что «След. предложение»
     *  (граница главы переходит в соседнюю). У края книги останавливаемся там, где
     *  он: доехать на меньшее число предложений лучше, чем не сдвинуться вовсе.
     *  Если не сдвинулись ни на шаг — позицию не трогаем (иначе озвучка «Где я»
     *  повторила бы то же место как результат перемотки). */
    private fun moveBySentences(delta: Int, count: Int) {
        val bk = book ?: return
        // 05.10.2026 (жалоба Сержа: «фразы повторяются, когда листаю»). Фраза
        // склеена из нескольких предложений (до четырёх, см. ReaderEngine.chunkSpan),
        // а шаг вперёд был ровно на одно — и мы вставали в СЕРЕДИНУ звучащей фразы,
        // перечитывая уже услышанное (журнал 18:53: «Тяжело! Тоска!» дважды).
        // Пока фраза звучит, шаг вперёд идёт ЗА ЕЁ КОНЕЦ. Назад — по-прежнему по
        // одному предложению: вернуться и переслушать одну фразу так и надо.
        val span = if (delta > 0) ReaderEngine.playingPhraseUnits() else 0
        val steps = count + (span - 1).coerceAtLeast(0)
        val base = if (delta < 0) backBase(bk) else chapterIdx to sentenceIdx
        var ch = base.first
        var s = base.second
        var left = steps
        while (left > 0) {
            var nextCh = ch
            var nextS = s + delta
            if (nextS < 0) {
                if (nextCh <= 0) break
                nextCh--
                nextS = bk.chapters[nextCh].sentences.size - 1
            } else if (nextS >= bk.chapters[ch].sentences.size) {
                if (ch + 1 >= bk.chapters.size) break
                nextCh = ch + 1
                nextS = 0
            }
            ch = nextCh
            s = nextS
            left--
        }
        if (left == steps) return
        goTo(ch, s)
        if (delta < 0) rememberBackStep(ch, s)
        startAfterStep()
    }

    /** Шаг по разделителям-подзаголовкам: «* * *», «— — —», «...» (26.09.2026).
     *
     *  Зачем отдельный шаг. В сборниках анекдотов и рассказов глав в файле часто
     *  нет вовсе (весь текст — одна секция FB2), а границы между вещами помечены
     *  только строкой из звёздочек. Тогда «следующая глава» перескакивать некуда,
     *  и такой шаг — единственный способ перейти к следующей вещи.
     *
     *  Идём ВПЕРЁД до ближайшего разделителя и встаём на строку ПОСЛЕ него: сам
     *  разделитель читать незачем, он и так пропускается как строка без букв.
     *  Назад — так же: находим предыдущий разделитель и встаём на начало той
     *  вещи, что за ним. Границу ищем и в соседних главах, как шаг по абзацам. */
    private fun moveBySeparator(delta: Int) {
        val bk = book ?: return
        if (delta > 0) {
            var ch = chapterIdx
            var s = sentenceIdx + 1
            while (ch < bk.chapters.size) {
                val cur = bk.chapters[ch].sentences
                while (s < cur.size) {
                    if (Roles.looksSeparator(cur[s].text)) {
                        // Встаём на первую строку следующей вещи.
                        var t = s + 1
                        while (t < cur.size && Roles.looksSeparator(cur[t].text)) t++
                        if (t < cur.size) {
                            goTo(ch, t)
                        } else if (ch + 1 < bk.chapters.size) {
                            goTo(ch + 1, 0)
                        } else {
                            goTo(ch, s)
                        }
                        startAfterStep()
                        return
                    }
                    s++
                }
                ch++
                s = 0
            }
            return
        }
        // Назад идём к ПРЕДЫДУЩЕМУ куску. Ближайший разделитель позади — это
        // граница, с которой начался ТЕКУЩИЙ кусок, поэтому его пропускаем и
        // ищем следующий назад: он и есть начало предыдущего. Без этого «назад»
        // вёл в начало текущего анекдота (жалоба Сержа 26.09.2026).
        var ch = chapterIdx
        var s = sentenceIdx - 1
        var seenSeparator = false
        while (ch >= 0) {
            val cur = bk.chapters[ch].sentences
            var prev = -1
            while (s >= 0) {
                if (Roles.looksSeparator(cur[s].text)) {
                    if (seenSeparator) { prev = s; break }
                    seenSeparator = true
                }
                s--
            }
            if (prev >= 0) {
                var t = prev + 1
                while (t < cur.size && Roles.looksSeparator(cur[t].text)) t++
                goTo(ch, if (t < cur.size) t else prev)
                startAfterStep()
                return
            }
            ch--
            if (ch >= 0) s = bk.chapters[ch].sentences.size - 1
        }
        // Разделитель позади был, а раньше него — ни одного: значит мы во ВТОРОМ
        // куске, и «назад» ведёт в начало первого. Не было ни одного разделителя
        // позади вовсе — идти некуда, остаёмся на месте (в обычной книге без
        // звёздочек этот жест так и должен молчать).
        if (seenSeparator && (chapterIdx != 0 || sentenceIdx != 0)) {
            goTo(0, 0)
            startAfterStep()
        }
    }

    /** Шаг по «главам» ([mode] — по какому уровню ходим: [CH_NAV_MAJOR] — крупные
     *  разделы, [CH_NAV_CHAPTERS] — главы без вложенных подразделов, [CH_NAV_ALL] —
     *  все заголовки). msg5220: уровень больше не настройка, а само действие
     *  кнопки/свайпа, поэтому приходит параметром. */
    private fun moveByChapter(delta: Int, mode: String = CH_NAV_ALL) {
        val stops = chapterStopIndexes(mode)
        if (stops.isEmpty()) return
        val cur = chapterIdx
        var target = -1
        if (delta > 0) {
            for (s in stops) if (s > cur) { target = s; break }
        } else {
            for (i in stops.indices.reversed()) if (stops[i] < cur) { target = stops[i]; break }
        }
        if (target < 0) return
        pushPlace() // #101: запомнить место, откуда ушли по главе
        goTo(target, 0)
        startAfterStep()
    }

    /** Шаг «Абзац» (msg2471) для кнопок «Пред.»/«След.» — тем же правилом, что
     *  кнопки гарнитуры (ReaderEngine.headsetParagraphTarget): первое предложение
     *  абзаца помечено парсером (Sentence.paragraphStart) по структуре книги —
     *  в FB2/EPUB это абзацы вёрстки, в TXT — куски, отделённые пустой строкой.
     *  Вперёд — к началу следующего абзаца (в главе кончились — в первую абзац
     *  следующей главы). Назад — из середины абзаца в его начало, ещё раз назад —
     *  в начало предыдущего абзаца; в начале книги — стоп. */
    private fun moveByParagraph(delta: Int) {
        val bk = book ?: return
        val cur = bk.chapters[chapterIdx].sentences
        if (delta > 0) {
            for (i in sentenceIdx + 1 until cur.size) {
                if (cur[i].paragraphStart) {
                    goTo(chapterIdx, i)
                    startAfterStep()
                    return
                }
            }
            if (chapterIdx + 1 >= bk.chapters.size) return
            val next = bk.chapters[chapterIdx + 1].sentences
            val i = next.indexOfFirst { it.paragraphStart }
            goTo(chapterIdx + 1, if (i >= 0) i else 0)
            startAfterStep()
            return
        }
        for (i in sentenceIdx - 1 downTo 0) {
            if (cur[i].paragraphStart) {
                goTo(chapterIdx, i)
                startAfterStep()
                return
            }
        }
        if (chapterIdx == 0) {
            if (sentenceIdx != 0) {
                goTo(0, 0)
                startAfterStep()
            }
            return
        }
        val prev = bk.chapters[chapterIdx - 1].sentences
        if (prev.isEmpty()) return
        val i = prev.indexOfLast { it.paragraphStart }
        goTo(chapterIdx - 1, if (i >= 0) i else 0)
        startAfterStep()
    }

    /** По каким «главам» ходят «Предыдущая/Следующая глава» и свайп-глава
     *  (настройка «Кнопки глав», 0.3.37). Фильтрует плоский список глав по
     *  разметке FB2: [CH_NAV_MAJOR] — только начала крупных разделов (parts),
     *  [CH_NAV_CHAPTERS] — главы без вложенных подразделов, [CH_NAV_ALL] —
     *  по всем (по умолчанию, поведение прежнее). Мелкие режимы [CH_NAV_SENT]/
     *  [CH_NAV_PARAGRAPH] (msg2539) сюда не доходят — кнопки и свайп-глава
     *  перехватывает chapterNavMove; если кто-то всё же зовёт moveByChapter при
     *  мелком режиме (например шаг «Глава» у «Пред./След.»), ведём себя как
     *  [CH_NAV_ALL] — полный список. Для TXT/EPUB иерархии нет — все режимы
     *  дают полный список. */
    private fun chapterStopIndexes(mode: String = CH_NAV_ALL): IntArray {
        val bk = book ?: return intArrayOf()
        val size = bk.chapters.size
        if (mode != CH_NAV_MAJOR && mode != CH_NAV_CHAPTERS) {
            return IntArray(size) { it }
        }
        val out = ArrayList<Int>(size)
        for (i in 0 until size) {
            val ch = bk.chapters[i]
            if (mode == CH_NAV_MAJOR) {
                if (ch.major) out.add(i)
            } else if (!ch.nested) {   // CH_NAV_CHAPTERS
                out.add(i)
            }
        }
        return out.toIntArray()
    }

    /** Имена четырёх кнопок читалки для скринридера и короткие надписи на них
     *  (msg5220): кнопка называется тем действием, которое на ней висит. Раньше
     *  имя следовало шагу из настроек (msg2471/2531) — теперь шаг и есть
     *  назначенное действие, поэтому источник один: палитра действий. Короткие
     *  подписи держим той же длины, что прежние «Пред.»/«След.»/«◀ Глава» —
     *  растягивать их запрещено (msg2431). Вызывается в onStart. */
    private fun updateButtonNames() {
        val views = listOf(
            binding.btnPrevChapter, binding.btnNextChapter,
            binding.btnPrevSentence, binding.btnNextSentence,
        )
        for (i in READER_BUTTONS.indices) {
            val b = READER_BUTTONS[i]
            views[i].contentDescription = readerButtonName(this, prefs, b)
            views[i].text = actionShort(this, prefs, readerButtonAction(prefs, b))
        }
    }


    /** msg5220: разовый перенос старых настроек в действия кнопок. Шаг «Пред./
     *  След.» и режим «Кнопки глав» были отдельными настройками — переводим их
     *  в действие каждой кнопки (поведение сохраняем как было), свайпы, у которых
     *  стоял «глава по режиму», разворачиваем в тот же конкретный уровень, а
     *  парные галочки конструктора — в четыре одиночных. KEY_STEP/KEY_CH_NAV
     *  после этого никто не пишет; читает их только разовый перенос —
     *  KEY_CH_NAV, следом за нами, в migrateHeadsetStep (msg5295). */
    private fun migrateReaderButtons() {
        if (prefs.getBoolean(KEY_BTN_MIGRATED, false)) return
        val chMode = prefs.getString(KEY_CH_NAV, CH_NAV_ALL) ?: CH_NAV_ALL
        val step = prefs.getString(KEY_STEP, STEP_SENTENCE) ?: STEP_SENTENCE
        fun level(prev: Boolean): String = when (chMode) {
            CH_NAV_SENT -> if (prev) G_PREV_SENT else G_NEXT_SENT
            CH_NAV_PARAGRAPH -> if (prev) G_PREV_PARA else G_NEXT_PARA
            CH_NAV_MAJOR -> if (prev) G_PREV_MAJOR else G_NEXT_MAJOR
            CH_NAV_CHAPTERS -> if (prev) G_PREV_CH else G_NEXT_CH
            else -> if (prev) G_PREV_HEADER else G_NEXT_HEADER
        }
        fun byStep(prev: Boolean): String = when (step) {
            STEP_PARAGRAPH -> if (prev) G_PREV_PARA else G_NEXT_PARA
            STEP_CHAPTER -> level(prev)
            else -> if (prev) G_PREV_SENT else G_NEXT_SENT
        }
        prefs.edit {
            putString(KEY_BTN_PREV_SENT, byStep(true))
            putString(KEY_BTN_NEXT_SENT, byStep(false))
            putString(KEY_BTN_PREV_CH, level(true))
            putString(KEY_BTN_NEXT_CH, level(false))
            // Свайп «глава» означал «по режиму» — разворачиваем в конкретный уровень,
            // иначе после обновления он бы молча сменил смысл.
            for (k in listOf(KEY_GESTURE_LEFT, KEY_GESTURE_RIGHT)) {
                when (prefs.getString(k, null)) {
                    G_PREV_CH -> putString(k, level(true))
                    G_NEXT_CH -> putString(k, level(false))
                }
            }
            // Конструктор экрана: пары → по одной кнопке.
            putBoolean(KEY_UI_PREV_SENT, prefs.getBoolean(KEY_UI_SENT, true))
            putBoolean(KEY_UI_NEXT_SENT, prefs.getBoolean(KEY_UI_SENT, true))
            putBoolean(KEY_UI_PREV_CH, prefs.getBoolean(KEY_UI_CHAPTERS, true))
            putBoolean(KEY_UI_NEXT_CH, prefs.getBoolean(KEY_UI_CHAPTERS, true))
            // msg5230: у «главы» на гарнитуре уровень жил в KEY_CH_NAV, пока шаг не
            // переехал в сам пункт списка (msg5295). Мелкие значения (предложение/
            // абзац) движок и раньше вёл как обычные главы — записываем это прямо,
            // чтобы перенос шага гарнитуры (migrateHeadsetStep) взял то, что человек
            // действительно слышит, а не выбор, которого у «главы» нет.
            if (chMode != CH_NAV_MAJOR && chMode != CH_NAV_CHAPTERS && chMode != CH_NAV_ALL) {
                putString(KEY_CH_NAV, CH_NAV_CHAPTERS)
            }
            putBoolean(KEY_BTN_MIGRATED, true)
        }
    }

    /** msg5295: уровень «главы» кнопки гарнитуры переехал из отдельной настройки
     *  («Шаг „главы“ на гарнитуре», ключ CH_NAV) в сам шаг кнопки — в списке шагов
     *  стало три главы-пункта вместо одного. Переносим по разу: у кого стояла
     *  «глава», получает именно тот уровень, по которому он и ходил. Свой
     *  рубильник, а не общий KEY_BTN_MIGRATED: тот у владельца уже поднят, и до
     *  его настроек гарнитуры мы бы не добрались. Значение по умолчанию у ключа
     *  берём CH_NAV_ALL — так его читал движок до этой правки
     *  (ReaderEngine.chapterStopIndexes), то есть ровно то, что человек слышал.
     *  Сам движок ключ больше не читает: уровень приходит от шага. */
    private fun migrateHeadsetStep() {
        if (prefs.getBoolean(KEY_HS_MIGRATED, false)) return
        val level = when (prefs.getString(KEY_CH_NAV, CH_NAV_ALL)) {
            CH_NAV_MAJOR -> HS_MAJOR
            CH_NAV_ALL -> HS_HEADER
            else -> HS_CHAPTER
        }
        prefs.edit {
            for (key in listOf(KEY_HS_PREV, KEY_HS_NEXT)) {
                if ((prefs.getString(key, HS_SENTENCE) ?: HS_SENTENCE) == HS_CHAPTER) {
                    putString(key, level)
                }
            }
            putBoolean(KEY_HS_MIGRATED, true)
        }
    }

    private fun goTo(ch: Int, s: Int) {
        // Любой переход сбрасывает память «шага назад» (см. [backStepAt]): цель
        // помним только для нажатий, идущих подряд одно за другим.
        forgetBackStep()
        ReaderEngine.goTo(ch, s)
    }

    // ---------------- Шаг назад, который идёт назад (29.09.2026) ----------------
    //
    // Жалоба Сержа: «жму «Пред.» несколько раз, а читается то же предложение
    // сначала». Так и было: шаг вставал на предложение назад, чтение продолжалось
    // и через секунду-две уходило на фразу вперёд, а следующее нажатие снова
    // считало «назад» от нового места — то есть возвращало в то же предложение.
    // Теперь цель шага назад запоминается, и пока нажатия идут подряд (до
    // backStepMs), каждый следующий шаг считается от прошлой цели: 1570 → 1569
    // → 1568 → 1567. Любой другой переход (тап по тексту, оглавление, ползунок,
    // закладка) память сбрасывает — там человек сам выбрал место.
    //
    // 19.10.2026: память переехала в движок ([ReaderEngine.backStepBase]) — она
    // нужна и кнопкам гарнитуры (там была ровно та же жалоба: «предложение назад,
    // а встаёт на начало текущего»). Здесь остались только короткие переходники,
    // чтобы окно и движок считали шаг назад ОДНОЙ памятью.

    /** Откуда считать шаг назад: от прошлой цели, если нажатия идут подряд. */
    private fun backBase(bk: BookDocument): Pair<Int, Int> {
        val at = ReaderEngine.backStepBase(bk)
        return at.chapter to at.sentence
    }

    private fun rememberBackStep(ch: Int, s: Int) = ReaderEngine.rememberBackStep(ch, s)

    private fun forgetBackStep() = ReaderEngine.forgetBackStep()

    /** Двойной тап по предложению (при чтении TalkBack'ом — активация строки).
     *  Всегда переводит читаемую позицию на это предложение; если чтение ещё
     *  не шло и в настройках включено «двойной тап начинает чтение» — начинаем
     *  озвучивать отсюда (см. [KEY_TAP_TO_PLAY]). */
    private fun onSentenceTapped(chapter: Int, sentence: Int) {
        if (book == null) return
        // 09.10.2026, просьба Сержа: «когда прокручиваю двумя пальцами книгу
        // снизу вверх, иногда начинается автоматическое чтение». В журнале это
        // видно прямо: рука тянет ленту, а диктор присылает ACTION_CLICK на
        // предложение под пальцем — и чтение стартует с него (23:39:59,
        // «действие #1: предложение 0, action=16» → «переход: глава 1, предл. 7»).
        //
        // ВАЖНО (урок того же вечера): сравнивать со ВРЕМЕНЕМ нельзя. Лента
        // доезжает сама после наших переходов и после речи, и настоящий выбор
        // места попадал в «окно после прокрутки»: Серж листает ленту и сразу
        // тыкает в нужное место — а касание пропускалось. Смотрим на КАСАНИЕ:
        // пропускаем лишь то, что пришло в ТОМ ЖЕ касании, в котором лента ехала
        // под пальцем. Отпустил и ткнул заново — это выбор места, он работает.
        val afterScroll = lastScrollDragDown != 0L && gestureDown == lastScrollDragDown
        if (afterScroll) {
            Diag.log(
                this, "a11y",
                "касание в тексте пропущено: это то же касание, что листало ленту — " +
                    "глава $chapter, предл. $sentence",
            )
            return
        }
        // Место в книге приходит уже разобранным (msg6322): у абзаца это
        // нажатое предложение, у заголовка главы — её начало.
        goTo(chapter, sentence)
        if (!playing && prefs.getBoolean(KEY_TAP_TO_PLAY, true)) requestStart()
    }

    // ---------------- Воспроизведение ----------------

    private fun togglePlay() {
        // 30.09.2026 (сборка 228): каждое нажатие «Читать/Пауза» пишем в журнал.
        // Жалоба Сержа «не срабатывало двойное касание на остановку книжки» по
        // журналу не разбиралась вовсе: нажатие кнопки не оставляло в нём ни
        // одной строки, и отличить «касание не дошло» от «дошло, но ничего не
        // сделало» было нечем.
        Diag.log(
            this, "activity",
            "нажата «Читать/Пауза»: чтение идёт=$playing, книга открыта=${book != null}, " +
                "книга грузится=$bookLoading",
        )
        // msg2679: «Читать» нажали, пока книга ещё открывается (тяжёлый PDF
        // разбирается в фоне) — нажатие не теряем: объявляем один раз и начнём
        // сами по готовности книги (см. openBook). Повторные нажатия в это окно
        // объявление не дублируют.
        if (book == null) {
            // 30.09.2026 (сборка 228): окно может потерять книгу (пересоздание
            // окна, возврат к живой книге), а движок при этом читает. Тогда
            // кнопка обязана поставить паузу, а не промолчать: на слух это и есть
            // «двойное касание на остановку не срабатывает».
            if (playing) {
                Diag.log(this, "activity", "«Пауза»: книга в окне пуста, но движок читает — ставлю паузу")
                pausePlayback(keepFocus = true)
                return
            }
            if (!bookLoading) {
                Diag.log(this, "activity", "нажатие без последствий: книги нет и она не открывается")
                return  // пустой экран (книги нет и не открывается)
            }
            if (!playWantedWhileLoading) {
                playWantedWhileLoading = true
                Diag.log(this, "activity", "play: книга ещё не готова — старт по готовности (msg2679)")
                binding.btnPlayPause.showStatus(
                    "Книга ещё открывается, чтение начнётся само"
                )
            }
            return
        }
        // Пользовательская пауза кнопкой — фокус держим (см. pausePlayback).
        if (playing) {
            playWantedWhileLoading = false
            pausePlayback(keepFocus = true)
        } else {
            startSpeakingCurrent()
        }
    }

    /** Пауза чтения. Логика (фокус, запись места, кнопка) — в движке: паузу
     *  нужно уметь делать и при чтении без окна. */
    private fun pausePlayback(keepFocus: Boolean = false, byFocusLoss: Boolean = false) =
        ReaderEngine.pausePlayback(keepFocus, byFocusLoss)

    /** Старт чтения с текущей позиции. Логика (guard места, фокус, медиа-сервис,
     *  кнопка) — в движке, ему стартовать нужно и при чтении без окна.
     *
     *  16.10.2026 (сборка 264x): перед стартом спрашиваем, жив ли синтезатор
     *  вообще. У Сержа TTS не работает в системе целиком — и наша читалка молчала
     *  вместе с ним, человек не понимал, почему книга не звучит. Теперь причина
     *  называется словами, а системные настройки мы только предлагаем открыть. */
    private fun startSpeakingCurrent() {
        if (blockIfTtsBroken()) return
        ReaderEngine.startSpeakingCurrent()
    }

    /** Синтезатор не может читать? Тогда объясняем словами, а не молчим. */
    private fun ttsProblem(): TtsHealth.Answer? = TtsHealth.systemProblem(this)
        ?: if (TtsHealth.engineUnusable) TtsHealth.Answer(TtsHealth.Problem.SILENT_ENGINE) else null

    /**
     * true — начинать чтение не надо: причину назвали словами и ОТКРЫЛИ выбор
     * синтезатора.
     *
     * 17.10.2026 (просьба Сержа: «выскакивает окошко, и там нужно сделать переход
     * к выбору синтезатора… без всяких кнопок „повторить“ и „закрыть“»). Прежде
     * здесь было окно с кнопками «Попробовать снова», «Настройки синтезатора» и
     * «Закрыть»: чтобы просто сменить голос, приходилось закрывать окно и искать
     * панель самому. Теперь причина звучит словами, а сразу за ней открывается
     * НАША панель «Голос чтения» ([toggleVoicePanel]) — там движок, язык, голоса,
     * скорость и первая строка «Читать», то есть из неё же можно начать читать
     * новым голосом. Системные настройки синтезатора остаются в меню «О программе»
     * и в Настройках — сюда их кнопку не тащим.
     *
     * Флаг «движок нерабочий» при этом снимаем: человек как раз идёт менять голос,
     * и следующее нажатие «Читать» должно СНОВА попробовать прочитать, а не
     * показать панель вместо чтения.
     */
    private fun blockIfTtsBroken(): Boolean {
        val a = ttsProblem() ?: return false
        Diag.log(this, "tts", "чтение не начинаю: синтезатор непригоден (${a.problem}) — открываю выбор голоса")
        binding.tvHeader.showStatus(TtsHealth.text(this, a))
        TtsHealth.reset()
        if (binding.voicePanel.visibility != View.VISIBLE) toggleVoicePanel()
        return true
    }

    /**
     * 28.09.2026 (код 174): «умный шаг» попробовали и убрали — он сам выбирал, по
     * чему идти, и выбор оказывался непредсказуемым (журнал Сержа: в сборнике
     * анекдотов уходил по редким разделителям через десятки анекдотов, а в книге с
     * двумя главами — по заголовкам, где идти было некуда).
     *
     *  У тех, кто успел назначить его на свайп, кнопку или гарнитуру, в настройках
     *  остался бы несуществующий номер действия — такой жест молча ничего не делал
     *  бы. Переносим на «Следующий/Предыдущий абзац»: ближайший по смыслу шаг, и в
     *  настройках сразу видно, что стоит.
     */
    private fun migrateSmartStep() {
        val gestures = mapOf("prev_smart" to G_PREV_PARA, "next_smart" to G_NEXT_PARA)
        val keys = listOf(KEY_GESTURE_LEFT, KEY_GESTURE_RIGHT) +
            READER_BUTTONS.flatMap { listOf(it.key, it.longKey) }
        val e = prefs.edit()
        var changed = false
        for (k in keys) {
            val v = prefs.getString(k, null) ?: continue
            gestures[v]?.let {
                e.putString(k, it)
                changed = true
            }
        }
        // Гарнитура: у неё свой список шагов, «умный» (значение "smart") становится
        // «абзацем».
        for (k in listOf(KEY_HS_PREV, KEY_HS_NEXT)) {
            if (prefs.getString(k, null) == "smart") {
                e.putString(k, HS_PARAGRAPH)
                changed = true
            }
        }
        if (changed) {
            e.apply()
            Diag.log(this, "nav", "умный шаг убран: перенёс назначенные жесты на абзац")
        }
    }

    // ---------------- UI ----------------

    /** displayTitle (msg2559) для окна ридера: ручное название из
     *  «Переименовать» > метаданные > имя файла. Всё это хранит запись
     *  библиотеки (BookRecord.displayTitle), а у открытого BookDocument только
     *  title/author — поэтому запись ищем по currentUri; без записи (книга ещё
     *  не в библиотеке) — title документа, затем имя файла. null — ни книги,
     *  ни имени. */
    private fun docDisplayTitle(): String? {
        val u = currentUri
        u?.let { BookStore.byUri(this, it)?.let { rec -> return rec.displayTitle } }
        return book?.title?.takeIf { it.isNotBlank() }
            ?: currentName?.takeIf { it.isNotBlank() }
    }

    /** msg4809/4811: шапка читалки — ДВА элемента: название (заголовок окна, первая
     *  остановка) и под ним автор (вторая строка, своя остановка — свайп вправо от
     *  названия).
     *  08.12.2026, просьба Сержа: «убрать название книги и автора, они крадут
     *  полезное пространство» — АВТОР С ЭКРАНА УШЁЛ совсем: он не меняется, а
     *  узнать его можно в окне «Книга и место» (тап по названию или по строке
     *  места). Строка осталась одна; если окно с автором когда-нибудь захотят
     *  вернуть на экран — достаточно снять эту GONE. */
    private fun setReaderHeader(title: String, author: String?) {
        binding.tvHeader.text = title
        binding.tvHeaderAuthor.text = author?.takeIf { it.isNotBlank() }.orEmpty()
        binding.tvHeaderAuthor.visibility = View.GONE
        // 28.09.2026, по документации: имя окна читалки — имя панели. Диктор
        // объявляет его сам, когда панель появляется или меняется, поэтому отдельно
        // уводить фокус на заголовок ради названия книги больше не нужно.
        TabNav.namePane(binding.root, title)
    }

    private fun refreshChrome() {
        val bk = book
        // displayTitle (msg2559): ручное название из «Переименовать» > метаданные
        // > имя файла; для открытой книги непусто, no_book остаётся только без
        // книги и без имени.
        val t = docDisplayTitle()
        // msg4809/4811: автор — второй строкой под названием, своим элементом.
        val headerText = t ?: getString(R.string.no_book)
        setReaderHeader(headerText, bk?.author)
        // msg1736/1739: window title окна — по фактическому названию книги (для
        // файлов вне записи оно известно только после разбора).
        if (bk != null) setTitle(headerText)
        val enabled = bk != null
        // msg2679: во время загрузки книги (bookLoading) кнопку «Читать» держим
        // активной — togglePlay поставит старт в очередь, а не потеряет нажатие
        // на disabled-кнопке. Остальные кнопки требуют готовой книги.
        binding.btnPlayPause.isEnabled = enabled || bookLoading
        binding.btnPrevSentence.isEnabled = enabled
        binding.btnNextSentence.isEnabled = enabled
        binding.btnPrevChapter.isEnabled = enabled
        binding.btnNextChapter.isEnabled = enabled
        binding.btnSpeedDown.isEnabled = enabled
        binding.btnSpeedUp.isEnabled = enabled
        binding.btnToc.isEnabled = enabled
        binding.btnSearch.isEnabled = enabled
        binding.seekProgress.isEnabled = enabled
        updatePlayButton()
        updatePosition()
    }

    private fun updatePlayButton() {
        // msg1644/1646 (0.3.68): TalkBack озвучивал смену кнопки несколько раз
        // подряд — из-за двух источников (contentDescription и текст менялись
        // отдельными событиями) + повторов. Один источник озвучки = ТЕКСТ, без
        // значка ▶/⏸ в строке (msg1144: значок скринридер читал отдельным словом)
        // и без contentDescription: одно изменение = одно объявление.
        binding.btnPlayPause.text =
            getString(if (playing) R.string.play_pause_pause else R.string.play_pause_play)
        // msg5561: вместе с подписью меняем и значок (треугольник ↔ две палочки).
        // Вторым источником озвучки он не становится: значок TalkBack не
        // объявляет, объявление по-прежнему одно — от текста (msg1644 был про
        // значок В САМОЙ строке кнопки, и он читался отдельным словом).
        // Приведение нужно потому, что ViewBinding типизирует поле по тегу
        // <Button>, а в Material-теме объект на самом деле MaterialButton.
        (binding.btnPlayPause as? MaterialButton)?.setIconResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
        )
        // #75 (msg5632): «Читать/Пауза» в панели голоса — первая строка набора
        // VoicePicker; подпись меняем там же, где и всё остальное в наборе.
        voicePicker?.refreshPlayLabel()
        MediaSessionService.setPlaying(playing)
        // 11.12.2026: в режиме без текста то же слово стоит крупно посередине
        // экрана — меняем его здесь же, чтобы оно никогда не врало.
        if (!prefs.getBoolean(KEY_UI_TEXT, true)) updateHiddenStatus()
    }

    /** Конструктор экрана (#58): по настройкам прячет или показывает элементы
     *  читалки. Вызывается при старте и при возврате из «Настроек» (onStart). */
    private fun applyReaderUi() {
        fun show(key: String, v: View, def: Boolean = true) {
            v.visibility = if (prefs.getBoolean(key, def)) View.VISIBLE else View.GONE
        }
        // msg5220: четыре кнопки прячутся по одной — после переназначения пара
        // врала бы (строка «главы», а за ней давно оглавление).
        show(KEY_UI_PREV_SENT, binding.btnPrevSentence)
        show(KEY_UI_NEXT_SENT, binding.btnNextSentence)
        show(KEY_UI_PLAY, binding.btnPlayPause)
        show(KEY_UI_PREV_CH, binding.btnPrevChapter)
        show(KEY_UI_NEXT_CH, binding.btnNextChapter)
        show(KEY_UI_SLIDER, binding.seekProgress)
        show(KEY_UI_POSITION, binding.tvPosition)
        // 08.12.2026, просьба Сержа: «прочитано/осталось» больше НЕ крадёт
        // строку экрана — время переехало в окно «Книга и место» (тап по строке
        // места). Галочка «Что показывать» остаётся: захочет — вернёт строку.
        show(KEY_UI_STATS, binding.tvStats, def = false)
        show(KEY_UI_TOC, binding.btnToc)
        show(KEY_UI_BOOKMARK, binding.btnBookmark)
        show(KEY_UI_SEARCH, binding.btnSearch)
        // Кнопку поиска убрали в конструкторе экрана — прячем и открытую панель.
        if (!prefs.getBoolean(KEY_UI_SEARCH, true)) closeSearchPanel()
        // 20.12.2026 (просьба Сержа): галочка «Кнопка „Ещё“» из настроек убрана,
        // кнопка видна всегда — через неё идут «Действия» диктора, словарь и журнал.
        binding.btnMore.visibility = View.VISIBLE
        show(KEY_UI_SPEED, binding.speedRow)
        show(KEY_UI_VOICE, binding.btnVoice)
        // 11.12.2026: режим «без текста» — вместо ленты предложений одна строка
        // о месте чтения. Всё остальное (шапка, ползунок, нижний ряд) остаётся
        // как есть: экран читается как плеер, а не как страница книги.
        val textShown = prefs.getBoolean(KEY_UI_TEXT, true)
        binding.sentenceList.visibility = if (textShown) View.VISIBLE else View.GONE
        binding.hiddenArea.visibility = if (textShown) View.GONE else View.VISIBLE
        if (!textShown) updateHiddenStatus()
        // В этом режиме ленты нет — диктору некуда вставать, кроме строки о
        // месте чтения. Просим фокус только когда книга открыта: на пустом
        // экране он мешал бы кнопке «Открыть файл».
        if (!textShown && book != null) binding.hiddenStatus.requestFocus()
        // Панель «Голос» развёрнута на весь экран — соседей прячем СНОВА
        // (29.09.2026). Это ответ на жалобу Сержа: «открываю из книги настройки
        // голоса, а там в самом низу опять ползунок книги». applyReaderUi
        // возвращает видимость по настройкам и про полноэкранную панель не знает:
        // он и перекрывал её при каждом onStart, то есть при возврате в книгу из
        // окна «Реплики» или из Настроек.
        if (voiceFullscreen) hideForVoicePanel()
    }

    /** Спрятать всё, кроме панели голоса: шапку, значок «⋮», кнопки поиска и
     *  закладки, место в книге, ползунок книги, статистику, скорость, главы и
     *  нижний ряд — и список предложений. Соседи скрываются СВОИМ значением
     *  (какое было видно до шторки), поэтому восстановление возвращает картину
     *  как была, а настройки показа применяются следом ([exitVoiceFullscreen]). */
    private fun hideForVoicePanel() {
        val root = binding.root as LinearLayout
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i)
            if (v !== binding.voiceArea) v.visibility = View.GONE
        }
        binding.sentenceList.visibility = View.GONE
        binding.hiddenArea.visibility = View.GONE
    }

    /** Подпись текущей скорости над рядом кнопок «Медленнее/Быстрее». */
    private fun speedText(rate: Float): String =
        "Скорость: " + RateSteps.label(rate)

    /** #102: какая скорость сейчас уместна — своя у книги (если запомнена) или
     *  глобальная из настроек. */
    private fun currentSpeed(): Float {
        if (book == null) return prefs.getFloat(KEY_SPEED, 1f)
        val bs = currentBookRecord()?.voiceSpeed
        return if (bs != null && bs > 0f) bs else prefs.getFloat(KEY_SPEED, 1f)
    }

    private fun refreshSpeedValue() {
        binding.tvSpeed.text = speedText(currentSpeed())
        // 24.10.2026: обычное чтение — голосом движка (как у @Voice), файловый
        // путь человек включает строкой «Читать файлами». Прежняя галочка
        // «Альтернативный способ чтения» переехала в этот же смысл, поэтому
        // altDirect = «не файловый путь» ([KEY_READ_FILES]).
        // [PrefsMigration] уже перенёс её выбор (см. BookVoiceApp).
        val voiceFirst = !prefs.getBoolean(KEY_READ_FILES, false)
        ReaderEngine.player?.altDirect = voiceFirst
        // msg5604: строка «Пауза между фразами» — подхватываем так же, на возврате
        // из «Настроек» (движок уже играющие фразы не переигрывает, значение
        // работает для следующих заготовок).
        ReaderEngine.player?.pauseKeepMs =
            prefs.getInt(KEY_PAUSE_KEEP, PAUSE_KEEP_DEFAULT)
    }

    /** Кнопки «Медленнее/Быстрее» (#58): шаг 0.1 по всему диапазону
     *  (`RateSteps.SPEED`, msg3929/msg3933; с 05.10.2026 он 0.5–10.0) — ровно как
     *  у слайдера в диалоге
     *  голоса. Если у книги запомнена своя
     *  скорость (#102) — меняем именно её, глобальную не трогаем.
     *  Если книга на паузе, новую скорость озвучиваем (во время чтения её
     *  слышно и так). */
    private fun nudgeSpeed(up: Boolean) {
        val cur = currentSpeed()
        val rate = RateSteps.neighbour(RateSteps.SPEED, cur, up)
        if (rate == cur) return
        if (currentBookRecord()?.voiceSpeed != null) {
            // Своя скорость книги: сохраняем в запись книги.
            savePerBook(perBookEngine, perBookVoice, rate)
        } else {
            prefs.edit { putFloat(KEY_SPEED, rate) }
        }
        if (player.isReady) player.speed = rate
        refreshSpeedValue()
        updateStats() // «Прочитано/осталось» пересчитывается под новую скорость.
        if (!playing) binding.tvSpeed.showStatus(speedText(rate))
    }

    internal fun updatePosition() {
        val bk = book
        if (bk == null) {
            binding.tvPosition.text = ""
            binding.seekProgress.max = 0
            binding.seekProgress.progress = 0
            binding.tvStats.text = ""
            return
        }
        // 30.10.2026: номер и всего глав берём из самой книги (см.
        // ReaderEngine.chapterPlaceLine): счёт разбора считал титул и предисловие
        // главами, и строка говорила «глава восьмая» там, где в книге пятая.
        // 12.11.2026, просьба Сержа: номер предложения ВЕРНУТЬ — «глава 5,
        // предложение 185». Пишется словом и без «из N»: это счётчик
        // прочитанного, а не дробь. Писать ли его вообще — выбор человека
        // ([PlaceLine]): «Глава и предложение» / «Только глава».
        // 08.12.2026, просьба Сержа: строка места стала ОДНОЙ кнопкой на весь
        // нижний блок — в неё переехал процент (раньше его несла строка
        // «прочитано/осталось», она под своей галочкой, по умолчанию убрана с
        // экрана), а название главы режется до одной строки. Тап — окно
        // «Книга и место».
        // 16.12.2026, просьба Сержа: общий процент из этой строки убран — он дублировал
        // строку времени и отвечал не на тот вопрос. Здесь теперь процент ГЛАВЫ, а
        // общий слышен с ползунка перемотки и из строки времени. Форму строки
        // выбирает человек ([PlaceLine]): «глава, предложение и % главы» /
        // «предложение из скольки» / «только глава».
        binding.tvPosition.text = ReaderEngine.chapterPlaceLine(
            withSentence = PlaceLine.withSentence(this),
            percent = if (PlaceLine.withChapterPercent(this)) ReaderEngine.PERCENT_CHAPTER
            else ReaderEngine.PERCENT_NONE,
            ofTotal = PlaceLine.withOfTotal(this),
            titleLimit = 34,
        )
        syncSlider()
        updateStats()
        if (!prefs.getBoolean(KEY_UI_TEXT, true)) updateHiddenStatus()
    }

    /** Глобальный номер текущего предложения по всей книге. */
    private fun currentGlobal(): Int =
        (chapterStart.getOrNull(chapterIdx) ?: 0) + sentenceIdx

    /** Синхронизировать бегунок слайдера с текущей позицией. */
    private fun syncSlider() {
        val total = chapterStart.lastOrNull() ?: 0
        if (scrubbing) return // пока палец на слайдере — недёргаем бегунок
        binding.seekProgress.max = (total - 1).coerceAtLeast(0)
        binding.seekProgress.progress = currentGlobal().coerceIn(0, (total - 1).coerceAtLeast(0))
        // msg4388: ползунок озвучивает TalkBack, и процент он считает сам —
        // делением progress/max с округлением, а строка статистики и запись
        // книги отбрасывают дробь (Сергей: «в книге на 1% меньше, чем на
        // полке»). Задаём ползунку наше число явно, чтобы он говорил ровно то
        // же, что видно в строке «(N%)» и что уезжает на полку. Приём тот же,
        // что у ползунков в диалогах ридера (addRateSliderTo/addVolumeSliderTo).
        //
        // 30.10.2026 (жалоба Сержа: «листаю — „Перемотка книги 24“, потом ни с
        // того ни с сего „Перемотка книги прочитано 24“»): подпись ползунка
        // больше НЕ ПЕРЕПИСЫВАЕТСЯ у самого вида. Любая запись в
        // `stateDescription` — это событие для диктора, и он объявляет его вслух.
        // Теперь подпись собирается на лету, когда диктор спрашивает состояние
        // (см. делегат в onCreate): пока ползунок крутят — только число, потом —
        // «прочитано N%». Молча, без лишней речи.
        // (Подпись задаёт AccessibilityDelegate, см. installSliderState)
    }

    /** msg4673: процент перемотки во время пальцевого драга по бегунку — чтобы
     *  он звучал ПО ХОДУ движения, а не только после отпускания. [progress] —
     *  значение самого бегунка: во время драга оно опережает позицию книги (её
     *  применяем на отпускании, scrubbing), поэтому считаем процент от бегунка —
     *  той же арифметикой, что [readPercent] (позиция * 100 / максимум).
     *
     *  Говорим через [View.announceForAccessibility] (как [announcePosition] на
     *  отпускании) — это канал, который скринридер Сергея уже слышит. Значение
     *  молчим дважды: только когда меняется целый процент (иначе на каждый пиксель
     *  драга) и не чаще, чем раз в [SCRUB_ANNOUNCE_MS] — быстрый проезд по всей
     *  книге иначе забил бы очередь речи десятками чисел. */
    private fun announceScrubPercent(progress: Int) {
        val max = binding.seekProgress.max
        if (max <= 0) return
        val pct = progress * 100 / max
        if (pct == lastScrubPct) return
        val now = SystemClock.uptimeMillis()
        if (now - lastScrubAt < SCRUB_ANNOUNCE_MS) return
        lastScrubPct = pct
        lastScrubAt = now
        binding.sentenceList.showStatus("$pct%")
    }

    /** Индексы для перемотки и статистики: начало каждой главы и слова по
     *  предложениям. Считается один раз при открытии книги, в фоне. */
    private fun computeProgressIndexes(doc: BookDocument): Pair<IntArray, LongArray> {
        val starts = IntArray(doc.chapters.size + 1)
        var g = 0
        for ((i, ch) in doc.chapters.withIndex()) {
            starts[i] = g
            g += ch.sentences.size
        }
        starts[doc.chapters.size] = g
        val cum = LongArray(g + 1)
        var words = 0L
        var idx = 0
        for (ch in doc.chapters) {
            for (s in ch.sentences) {
                words += countWords(s.text)
                cum[idx + 1] = words
                idx++
            }
        }
        return starts to cum
    }

    private fun countWords(t: String): Int {
        var n = 0
        var inWord = false
        for (c in t) {
            if (c.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                n++
                inWord = true
            }
        }
        return n
    }

    /** Процент прочитанного на текущей позиции — по месту среди предложений
     *  книги, той же «линейкой», что слайдер перемотки (msg1380: слайдер
     *  считал по предложениям, а в запись писался процент по словам — главы
     *  разной плотности давали на одном месте разные числа, например 25% и
     *  35%). Теперь сохраняем в запись ([BookRecord.readPct]) и показываем
     *  в статистике ровно тот процент, что читает слайдер. */
    private fun readPercent(): Int {
        val total = chapterStart.lastOrNull() ?: 0
        if (total <= 1) return 0
        // Та же арифметика, что у слайдера: max = total−1, прогресс = currentGlobal.
        val g = currentGlobal().coerceIn(0, total - 1)
        return g * 100 / (total - 1)
    }

    /** Строка «прочитано/осталось» — грубая оценка по количеству слов и
     *  скорости (~150 слов/мин на скорости 1.0x), не хронометраж. */
    private fun updateStats() {
        val total = chapterStart.lastOrNull() ?: 0
        if (total <= 0 || cumWords.size < 2) {
            binding.tvStats.text = ""
            return
        }
        val g = currentGlobal().coerceIn(0, total)
        val wpm = (150f * currentSpeed()).coerceAtLeast(20f)
        val readWords = cumWords.getOrNull(g) ?: 0L
        val totalWords = cumWords.getOrNull(total) ?: readWords
        val remainWords = (totalWords - readWords).coerceAtLeast(0L)
        val pct = readPercent()
        // 16.12.2026, просьба Сержа: процент книги больше не дублируется — в строке
        // места сидит процент главы, а общий человек спрашивает у ползунка перемотки
        // («Перемотка книги, прочитано N%», то же число, что уезжает в запись книги).
        // Ползунок спрятан галочкой «Что показывать» — тогда процент возвращается
        // сюда: без него в интерфейсе общего прогресса не осталось бы вовсе.
        val sliderHidden = !prefs.getBoolean(KEY_UI_SLIDER, true)
        binding.tvStats.text = if (sliderHidden) {
            getString(
                R.string.reader_time_statistics, fmtMin(readWords / wpm), fmtMin(remainWords / wpm), pct,
            )
        } else {
            getString(R.string.reader_time_statistics_time, fmtMin(readWords / wpm), fmtMin(remainWords / wpm))
        }
        // msg4377 (диагностика): Сергей сравнил «в полке 2%, а в книжке 3%».
        // В журнал пишем КАЖДУЮ смену процента на экране — тогда видно, что
        // именно показывала книга в тот момент, когда полка показывала другое.
        if (pct != lastLoggedPct) {
            lastLoggedPct = pct
            // msg4388: рядом с процентом на экране пишем процент ИЗ ЗАПИСИ книги —
            // то число, которое прямо сейчас показала бы полка. Если Сергей
            // видит «в книге на 1% меньше», здесь будет видно, расходятся ли
            // числа в один и тот же момент или дело в разном времени записи.
            val recPct = currentUri?.let { BookStore.byUri(this, it)?.readPct } ?: -1
            Diag.log(this, "activity",
                "на экране $pct% (глава $chapterIdx, предл. $sentenceIdx), в записи $recPct%")
        }
    }

    /** Строка вместо текста в режиме «как аудиокнига» (11.12.2026, просьба
     *  Сержа). Одно слово — что сделает касание: «Пауза» при чтении, «Читать»
     *  на паузе; те же слова, что на кнопке внизу. Главу, процент и остаток
     *  сюда НЕ дублируем: они в строке над ползунком (жалоба Сержа «очень много
     *  информации получается, шум»).
     *
     *  12.12.2026: если у книги есть обложка, на этом месте стоит она, а слово
     *  уходит в описание для диктора — без картинки в обходе и без пустого
     *  узла: касание и озвучка остаются те же, что были. */
    private fun updateHiddenStatus() {
        val word = if (book == null) {
            ""
        } else {
            getString(if (playing) R.string.play_pause_pause else R.string.play_pause_play)
        }
        val cover = if (word.isEmpty()) null else readerCover()
        binding.hiddenCover.visibility = if (cover != null) View.VISIBLE else View.GONE
        if (cover != null) binding.hiddenCover.setImageBitmap(cover)
        binding.hiddenStatus.text = if (cover != null) "" else word
        binding.hiddenStatus.contentDescription = if (cover != null) word else null
    }

    /** Обложка текущей книги для середины экрана. Достаётся тем же [BookCovers],
     *  что и на полке, в одной нитке и с кэшем на диске; пока её нет — null, и
     *  показывается слово. Для книги без картинки обратного вызова не будет
     *  вовсе (BookCovers помнит такие книги), слово так и останется. */
    private fun readerCover(): Bitmap? {
        val u = currentUri ?: return null
        if (coverUri != u) {
            coverUri = u
            coverBitmap = null
            val rec = runCatching { BookStore.byUri(this, u) }.getOrNull() ?: return null
            val w = binding.hiddenCover.width.takeIf { it > 0 }
                ?: (resources.displayMetrics.widthPixels - dp2px(48f))
            val h = binding.hiddenCover.height.takeIf { it > 0 } ?: (w * 3 / 2)
            BookCovers(applicationContext, w, h).request(rec) { bmp ->
                if (coverUri == u) {
                    coverBitmap = bmp
                    if (!prefs.getBoolean(KEY_UI_TEXT, true)) updateHiddenStatus()
                }
            }
        }
        return coverBitmap
    }

    /** Минуты → «12 мин» / «1 ч 5 мин». Доли меньше минуты показываем «<1 мин». */
    private fun fmtMin(mins: Float): String {
        val mm = mins.roundToInt()
        return when {
            mm <= 0 -> "<1 мин"
            mm < 60 -> "$mm мин"
            else -> {
                val h = mm / 60
                val r = mm % 60
                if (r == 0) "$h ч" else "$h ч $r мин"
            }
        }
    }

    // ---------------- Оглавление и слайдер ----------------

    /** Диалог «Оглавление»: список глав (и закладки книги, если есть),
     *  выбор прыгает к началу главы. */
    private fun showTocDialog() {
        val bk = book ?: return
        val bms = loadBookmarks()
        val bmHeader = if (bms.isEmpty()) null else getString(R.string.bm_toc_entry, bms.size)
        // 09.12.2026 (просьба Сержа «как в содержании бумажной книги, только
        // проценты»): к названию главы добавляем её НАЧАЛО в процентах книги.
        // Считаем по знакам текста: длины глав известны сразу после разбора,
        // ничего мерить не надо. Первая строка всегда «0%» — это честно.
        val lens = bk.chapters.map { ch -> ch.sentences.sumOf { it.text.length } }
        val total = lens.sum()
        var acc = 0
        val titles = bk.chapters.mapIndexed { i, ch ->
            val title0 = ch.title?.takeIf { it.isNotBlank() } ?: "Глава ${i + 1}"
            val title = if (total > 0)
                getString(R.string.toc_pct, title0, acc * 100 / total)
            else title0
            acc += lens[i]
            // ЦИФРЫ В НАЧАЛЕ СТРОКИ НЕТ (16.10.2026, просьба Сержа). Прежде
            // строка была «7. Название главы», и диктор читал «семь, название…»
            // — то есть номер главы ДО её имени («первая глава один, второй
            // глава пять»). Порядок и так виден по списку, а где ты сейчас —
            // говорит пометка «сейчас» и строка места.
            if (i == chapterIdx) getString(R.string.toc_current, title)
            else title
        }
        val items = if (bmHeader == null) titles.toTypedArray() else arrayOf(bmHeader) + titles
        // msg6171: оглавление открывается на текущей главе, а не с начала
        // списка. setItems всегда строит список с нулевой прокруткой, поэтому
        // диалог создаём сами и после показа ставим выбор на строку текущей
        // главы (первой строкой идут закладки, если они есть, — отсюда сдвиг).
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.toc_title)
            .setItems(items) { _, which ->
                if (bmHeader != null && which == 0) {
                    showBookmarksList(loadBookmarks())
                    return@setItems
                }
                pushPlace() // #101: глава по оглавлению — явный переход
                goTo(which - if (bmHeader == null) 0 else 1, 0)
                announcePosition()
                // Выбранная глава в оглавлении сразу начинает читаться (если
                // включено в настройках, KEY_TOC_PLAY): когда чтение шло, goTo
                // уже продолжает с неё; стояло на паузе — запускаем сами
                // (движок может быть не готов — requestStart сам подождёт).
                if (!playing && prefs.getBoolean(KEY_TOC_PLAY, true)) requestStart()
            }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.setOnShowListener {
            val list = dlg.listView ?: return@setOnShowListener
            val row = chapterIdx + if (bmHeader == null) 0 else 1
            if (row in items.indices) list.setSelection(row)
        }
        dlg.show()
    }

    /** ОКНО «КНИГА И МЕСТО» (08.12.2026, просьба Сержа: «автор с экрана долой,
     *  всё в одно окно, по строчкам свайпами»). Открывается тапом по названию
     *  книги или по строке места. Простой список строк — MaterialAlertDialog
     *  с setItems: диктор ходит по ним свайпами, каждая читается целиком,
     *  закрывается Назад. Никаких кнопок внутри: окно только показывает.
     *  Числа берутся из того, что уже считается для слайдера, статистики и
     *  полки; «сегодня» ведёт [DayRead]. */
    private fun showBookInfo() {
        val bk = book ?: return
        val rec = currentUri?.let { BookStore.byUri(this, it) }
        val pct = readPercent()
        val rows = ArrayList<String>()
        val author = bk.author?.takeIf { it.isNotBlank() }
            ?: rec?.author?.takeIf { it.isNotBlank() }
        rows.add("Автор: " + (author ?: "не указан"))
        val ser = rec?.series?.takeIf { it.isNotBlank() }
        if (ser != null) {
            val no = rec?.seriesNo?.takeIf { it.isNotBlank() }
            rows.add("Серия: $ser" + if (no != null) ", номер $no" else "")
        }
        val ch = bk.chapters.getOrNull(chapterIdx)
        val chTitle = if (ch == null || ch.autoTitle) "" else ch.title?.trim().orEmpty()
        if (chTitle.isNotEmpty()) rows.add("Глава: $chTitle")
        else rows.add("Глава: " + ReaderEngine.chapterPlaceLine(withSentence = false))
        val chSent = ch?.sentences?.size ?: 0
        if (chSent > 0) rows.add(
            "Предложение: ${(sentenceIdx + 1).coerceAtMost(chSent)} из $chSent в главе"
        )
        val total = chapterStart.lastOrNull() ?: 0
        if (total > 0) rows.add(
            "Книга: предложение ${currentGlobal() + 1} из $total · прочитано $pct%"
        )
        val today = DayRead.todayMinutes(this)
        rows.add(
            "Сегодня читали: " + if (today <= 0) "меньше минуты" else fmtMin(today.toFloat())
        )
        // Время всей книги и остаток — та же оценка, что была в скрытой строке
        // «прочитано/осталось» (~150 слов/мин на скорости 1.0).
        if (total > 0 && cumWords.size >= 2) {
            val g = currentGlobal().coerceIn(0, total)
            val wpm = (150f * currentSpeed()).coerceAtLeast(20f)
            val readWords = cumWords.getOrNull(g) ?: 0L
            val totalWords = cumWords.getOrNull(total) ?: readWords
            rows.add("Всего в книге: примерно " + fmtMin(totalWords / wpm))
            rows.add(
                "Осталось читать: примерно " +
                    fmtMin(((totalWords - readWords).coerceAtLeast(0L)) / wpm)
            )
        }
        val last = rec?.lastOpenedAt ?: 0L
        if (last > 0) rows.add("Последний раз читали: " + dayLabel(last))
        val fileName = rec?.name ?: currentName ?: ""
        if (fileName.isNotEmpty()) {
            val ext = fileName.substringAfterLast('.', "")
            var size = ""
            val u = currentUri.orEmpty()
            if (u.startsWith("file://")) {
                val f = runCatching { File(u.toUri().path ?: "") }.getOrNull()
                if (f?.isFile == true) size = ", " + fmtKb(f.length())
            } else if (u.startsWith("content://")) {
                size = contentSizeLabel(u)
            }
            if (ext.isNotEmpty()) rows.add("Файл: $ext$size — $fileName")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle((docDisplayTitle() ?: getString(R.string.app_name)) + " · $pct%")
            .setItems(rows.toTypedArray(), null)
            .show()
    }

    /** «сегодня», «вчера», иначе «8 декабря 2026». */
    private fun dayLabel(ms: Long): String {
        val now = java.util.Calendar.getInstance()
        val then = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        if (now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
            now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
        ) return "сегодня"
        now.add(java.util.Calendar.DAY_OF_YEAR, -1)
        if (now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
            now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
        ) return "вчера"
        val f = java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.forLanguageTag("ru"))
        return f.format(java.util.Date(ms))
    }

    private fun fmtKb(b: Long): String =
        if (b >= 1_048_576) "${"%.1f".format(b / 1_048_576.0)} МБ"
        else "${((b + 1023) / 1024).coerceAtLeast(1)} КБ"

    /** Размер content://-файла через провайдер; пусто, если не сказал. */
    private fun contentSizeLabel(u: String): String = runCatching {
        val cur = contentResolver.query(
            u.toUri(), arrayOf(android.provider.OpenableColumns.SIZE), null, null, null,
        ) ?: return ""
        cur.use { if (it.moveToFirst() && !it.isNull(0)) ", " + fmtKb(it.getLong(0)) else "" }
    }.getOrDefault("")

    /** Перепрыгнуть на глобальное предложение (слайдер перемотки). [announce] —
     *  подтверждать голосом, куда прыгнули: включаем на отпускании пальцевого
     *  драга; на пошаговых свайпах TalkBack не дублируем — их значение он и
     *  так озвучивает сам. */
    private fun jumpToGlobal(gTarget: Int, announce: Boolean = true) {
        val bk = book ?: return
        val total = chapterStart.lastOrNull() ?: return
        if (total <= 0) return
        val g = gTarget.coerceIn(0, total - 1)
        var ch = 0
        while (ch + 1 < chapterStart.size && chapterStart[ch + 1] <= g) ch++
        val s = (g - chapterStart[ch]).coerceIn(0, bk.chapters[ch].sentences.size - 1)
        pushPlace() // #101: перемотка слайдером — явный переход
        goTo(ch, s)
        if (announce) announcePosition()
    }

    /** Проговорить, куда прыгнули (оглалвление/слайдер) — TalkBack читает
     *  строку позиции, даже если фокус остался на кнопке. */
    /** Слово о типе строки («Абзац», «Разделитель») даётся всегда: с 20.12.2026
     *  настройка «Названия строк в тексте» убрана из настроек по просьбе Сержа, а
     *  метки остались — по ним слышно, что жест перехода сработал. Функция держится
     *  как одна точка правки: решит вернуть выключатель, править одно место. */
    private fun kindIfLineNames(res: Int): Int? = res

    /** Объявить место, куда встали. [kindRes] — слово о ТИПЕ границы
     *  («Разделитель», «Заголовок»): по нему слышно, сработал ли жест, ведь
     *  сама строка места одинакова после любого прыжка. [withTitle] — добавить
     *  название главы (для прыжков по главам и заголовкам).
     *
     *  12.11.2026, просьба Сержа: «может, когда прыгаешь кнопками, не озвучивать
     *  это — будет много слишком шума когда листаешь». Номер предложения В СТРОКЕ
     *  НА ЭКРАНЕ остаётся (его видно и слышно по касанию), а в объявлении прыжка
     *  его нет: при листании кнопками это была бы трескотня. Поэтому место берём
     *  у движка БЕЗ предложения, а не из [android.widget.TextView] строки. */
    private fun announcePosition(
        kindRes: Int? = null,
        withTitle: Boolean = false,
        withSentence: Boolean = false,
    ) {
        val place = ReaderEngine.chapterPlaceLine(withSentence = withSentence)
        val title = if (withTitle) {
            // 0.4.71: название, которое придумали МЫ («Стр. N» у PDF без закладок),
            // вслух не читаем. У PDF каждая страница — глава, поэтому здесь и
            // звучал номер страницы на каждом переходе (09.10.2026: Серж слышал
            // его в книге «Звонок для родителя»).
            val ch = book?.chapters?.getOrNull(chapterIdx)
            if (ch == null || ch.autoTitle) "" else ch.title?.trim().orEmpty()
        } else {
            ""
        }
        // 08.12.2026: с новой строкой места название УЖЕ в начале строки —
        // второй раз его не лепим, иначе при прыжке слышно «название, название».
        val t = title.trimEnd('…')
        val extra = if (t.isNotEmpty() && place.contains(t)) "" else title
        val head = kindRes?.let { getString(it) }
        val body = listOf(place, extra).filter { it.isNotBlank() }.joinToString(", ")
        val txt = when {
            head == null -> body
            body.isBlank() -> head
            else -> "$head. $body"
        }
        if (txt.isNotBlank()) binding.sentenceList.showStatus(txt)
    }

    // ---------------- Поиск по книге ----------------

    /** Кнопка «Поиск»: панель уже открыта — прячем её, иначе показываем
     *  с фокусом в поле ввода. */
    private fun onSearchButtonTap() {
        if (book == null) return
        // Поиск и шторка голоса одновременно не нужны.
        if (voicePanelOpen()) hideVoicePanel()
        // 06.12.2026 (просьба Сержа): поиск открывается ОКНОМ поверх книги, как в
        // Google: поле ввода, история списком, строка «Искать: слово». Всплывающий
        // список подсказок у поля ложился на клавиатуру, и набрать слово было
        // нельзя. Полоска с «Назад/Далее/Закрыть» появляется уже после поиска.
        openSearchSheet()
    }

    /** Окно ввода слова для поиска по книге.
     *
     *  07.12.2026, решение Сержа: «во время поиска чтения на паузу». Пока окно
     *  открыто, движок молчит — иначе он читает книгу поверх окна и диктора не
     *  слышно. Если человек окно закрыл, ничего не найдя, чтение возвращается
     *  само; если поиск запущен — остаётся на паузе: сначала надо услышать
     *  результат. */
    private fun openSearchSheet() {
        val wasPlaying = playing
        if (wasPlaying) pausePlayback(keepFocus = true)
        var searched = false
        SearchSheet(
            this,
            SearchHistory.BOOK,
            hint = getString(R.string.search_field_hint),
            onSearch = { q ->
                searched = true
                searchWith(q)
            },
            onVoice = { startVoiceSearch() },
            onDismiss = {
                if (!searched && wasPlaying && book != null) startSpeakingCurrent()
            },
        ).show()
    }

    /** Поиск словом из окна: слово встаёт в поле панели, панель показывается
     *  (по ней ходят «Назад/Далее»), дальше обычный проход по книге. */
    private fun searchWith(q: String) {
        if (book == null) return
        hideKeyboard()
        binding.etSearch.setText(q)
        binding.etSearch.setSelection(q.length)
        runSearch(q)
    }

    private fun onSearchLongPress() {
        if (book == null) return
        // msg6179: как и в каталоге (msg6175) — сперва глушим диктора. Своё
        // объявление кнопки («Поиск», жест долгого нажатия) он читает в тот же
        // миг, и этот голос уходил в микрофон вместо слова владельца. Пауза
        // 400 мс — чтобы interrupt() попал в речь, а не до неё.
        A11y.hush(this)
        Diag.log(this, "voice", "долгое нажатие 🔍 в книге: глушу диктора, микрофон через 400 мс")
        binding.root.postDelayed({
            if (!isFinishing && book != null) startVoiceSearch()
        }, 400)
    }

    private fun searchPanelOpen(): Boolean =
        binding.searchPanel.isVisible

    private fun voicePanelOpen(): Boolean =
        binding.voicePanel.isVisible

    private fun openSearchPanel(focusField: Boolean) {
        if (book == null) return
        binding.searchPanel.visibility = View.VISIBLE
        if (focusField) {
            binding.etSearch.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(binding.etSearch, 0)
        }
    }

    private fun closeSearchPanel() {
        binding.searchPanel.visibility = View.GONE
        searchGen++ // идущий в фоне поиск больше не нужен
        searchMatches = emptyList()
        searchCurrent = -1
        searchRunning = false
        searchQuery = ""
        binding.tvSearchResult.text = ""
        hideKeyboard()
    }

    /** Спрятать клавиатуру. Голоса здесь нет нарочно: пуск поиска сам говорит,
     *  что он делает, а на каждый вызов эта функция только убирает клавиатуру. */
    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    /** Пуск поиска с КЛАВИШИ «Поиск» на клавиатуре. Поиску по мере ввода сказано
     *  «нет» (Серж, 12.11.2026: «вдруг я что-то набираю, потом отвлёкся, а он уже
     *  пошёл искать»), поэтому пуск всегда явный: клавиша «Поиск» или кнопка
     *  «Далее» (см. [stepSearch] — отдельной «Найти» в панели больше нет). */
    private fun searchFromField() {
        if (book == null) return
        hideKeyboard()
        val raw = binding.etSearch.text?.toString().orEmpty()
        val q = SearchMatch.normalizeNeedle(raw)
        if (q.isEmpty()) {
            searchGen++ // начатый проход больше не нужен
            searchRunning = false
            searchMatches = emptyList()
            searchCurrent = -1
            searchQuery = ""
            Diag.log(this, "search", "пуск поиска: в поле пусто — прошу ввести слово")
            binding.etSearch.showStatus(getString(R.string.search_empty_hint))
            binding.etSearch.requestFocus()
            return
        }
        runSearch(q)
    }

    /** Полный проход по книге в фоне. Результат — список (глава, предложение) в
     *  КРУГОВОМ порядке: сначала всё от текущего места вперёд, потом с начала
     *  книги. Так «Далее» всегда значит «вперёд по книге», а первое совпадение —
     *  самое ближайшее.
     *
     *  12.11.2026, жалоба Сержа: «ввёл слово, нажал „Найти“, потом „Далее“ — а она
     *  ничего не делает». Три причины, и все три закрыты:
     *  1) молчание на старте. Проход быстрый (см. [SearchMatch]), но если он
     *     затянулся дольше [SEARCH_SLOW_MS], вслух говорим «ищу …»;
     *  2) молчание «Далее», пока список пуст (см. [stepSearch]) — теперь кнопка
     *     объясняет причину;
     *  3) слово не находилось из-за точного сравнения (регистр, `ё`, лишние
     *     пробелы) — сравнение стало терпимым, а «не нашёл» называется словом
     *     через то, что искали. */
    private fun runSearch(query: String) {
        val bk = book ?: return
        val needle = SearchMatch.normalizeNeedle(query)
        if (needle.isEmpty()) {
            // Сюда можно прийти только из голосового ввода (слово распознали
            // пустым) — молчать нельзя: скажем то же, что и «Найти» с пустым
            // полем.
            Diag.log(this, "search", "поиск: запрос пустой (голосовый ввод ничего не принёс)")
            binding.sentenceList.showStatus(getString(R.string.search_empty_hint))
            return
        }
        val gen = ++searchGen
        searchQuery = needle
        // 06.12.2026: полоска «Назад/Далее/Закрыть» нужна уже после поиска — слово
        // пришло из окна поиска, поле панели его показывает.
        openSearchPanel(focusField = false)
        // 06.12.2026: запрос запоминаем для подсказок поля поиска (и из поля, и
        // из голосового ввода).
        SearchHistory.remember(this, SearchHistory.BOOK, query.trim())
        searchMatches = emptyList()
        searchCurrent = -1
        searchRunning = true
        val fromCh = chapterIdx
        val fromSent = sentenceIdx
        val startedAt = android.os.SystemClock.elapsedRealtime()
        Diag.log(
            this, "search",
            "поиск «$needle»: старт от главы $fromCh, предложения $fromSent (глав ${bk.chapters.size})"
        )
        // «Ищу» — только если проход не успел быстро, иначе над результатом
        // висело бы два голоса подряд.
        val slowFuse = Runnable {
            if (gen == searchGen && searchRunning) {
                binding.sentenceList.showStatus(
                    getString(R.string.search_started, needle)
                )
            }
        }
        handler.postDelayed(slowFuse, SEARCH_SLOW_MS)
        Thread {
            val found = ArrayList<Pair<Int, Int>>()
            val chs = bk.chapters
            val n = chs.size
            for (step in 0 until n) {
                if (gen != searchGen) return@Thread // панель закрыли или ищут другое
                val ci = (fromCh + step) % n
                val sentences = chs[ci].sentences
                val start = if (step == 0) fromSent else 0
                for (si in start until sentences.size) {
                    if (SearchMatch.contains(sentences[si].text, needle)) found.add(ci to si)
                }
            }
            val ms = android.os.SystemClock.elapsedRealtime() - startedAt
            handler.post {
                if (gen != searchGen) return@post
                handler.removeCallbacks(slowFuse)
                searchRunning = false
                Diag.log(
                    this, "search",
                    "поиск «$needle»: совпадений ${found.size} за $ms мс"
                )
                if (found.isEmpty()) {
                    binding.tvSearchResult.text = getString(R.string.search_none)
                    binding.sentenceList.showStatus(
                        getString(R.string.search_none_for, needle)
                    )
                    return@post
                }
                searchMatches = found
                searchCurrent = 0
                jumpToMatch()
            }
        }.start()
    }

    /** Переход к текущему совпадению. Если чтение шло — [goTo] сам продолжит его
     *  с нового места. Стояло на паузе — озвучиваем счётчик и, если в настройках
     *  включено «Читать сразу при переходе к найденному слову», через паузу
     *  начинаем читать найденное предложение (TalkBack успеет договорить). */
    private fun jumpToMatch() {
        val m = searchMatches.getOrNull(searchCurrent) ?: return
        val wasPlaying = playing
        pushPlace() // #101: переход к найденному — явный переход
        goTo(m.first, m.second)
        updateSearchCounter()
        if (wasPlaying) return
        binding.sentenceList.showStatus(searchCounterText())
        if (prefs.getBoolean(KEY_SEARCH_PLAY, true)) {
            handler.postDelayed({
                if (!playing && book != null) requestStart()
            }, 450)
        }
    }

    /** «Далее»/«Назад» — одна кнопка на два дела (12.11.2026, решение Сержа:
     *  «убрать кнопку поиска, оставить кнопку „Далее“, которая после ввода будет
     *  продолжать поиск»). Отдельной «Найти» в панели больше нет:
     *   - слово в поле НЕ равно тому, что уже искали (или поиска ещё не было) —
     *     ЭТА кнопка ищет это слово;
     *   - поиск был и нашёл — шагаем вперёд, «Назад» — назад;
     *   - поиск был ЭТИМ ЖЕ словом и ничего не нашёл — говорим про это, второй
     *     раз тот же проход не запускаем: иначе кнопка ходила бы по кругу.
     *  Кнопка НИКОГДА не молчит (прежняя жалоба: «нажал „Далее“ — ничего не
     *  делает», потому что при пустом списке она молча выходила). */
    private fun stepSearch(delta: Int) {
        if (searchRunning) {
            Diag.log(this, "search", "«Далее» во время прохода — говорю „ещё ищу“")
            binding.sentenceList.showStatus(getString(R.string.search_wait))
            return
        }
        val q = SearchMatch.normalizeNeedle(binding.etSearch.text?.toString().orEmpty())
        if (q.isEmpty()) {
            Diag.log(this, "search", "«Далее»: поле пустое — прошу ввести слово")
            binding.etSearch.showStatus(getString(R.string.search_empty_hint))
            binding.etSearch.requestFocus()
            return
        }
        if (q != searchQuery) {
            Diag.log(this, "search", "«Далее» как пуск: ищем «$q»")
            hideKeyboard()
            runSearch(q)
            return
        }
        if (searchMatches.isEmpty()) {
            Diag.log(this, "search", "«Далее»: «$q» уже искали, совпадений нет")
            binding.sentenceList.showStatus(
                getString(R.string.search_none_for, q)
            )
            return
        }
        val n = searchMatches.size
        searchCurrent = ((searchCurrent + delta) % n + n) % n
        jumpToMatch()
    }

    private fun updateSearchCounter() {
        binding.tvSearchResult.text = searchCounterText()
    }

    private fun searchCounterText(): String {
        val n = searchMatches.size
        if (n == 0) return getString(R.string.search_none)
        return getString(R.string.search_counter, searchCurrent + 1, n)
    }

    /** Голосовой ввод — из долгого нажатия на «Поиск» и с кнопки-микрофона в
     *  панели. Слушаем микрофон САМИ (msg6270, тот же путь, что в каталоге с
     *  msg4755): системное окно распознавания поднималось ~2 с, и всё это
     *  время диктор читал его подсказку — этот голос уходил в микрофон вместо
     *  слова владельца. Своему распознавателю никто не мешает: окно никуда не
     *  уходит — после возврата перечитывать нечего.
     *
     *  msg6404: о готовности сообщает сам распознаватель — его собственный
     *  сигнал слышен и без нашего. Свой [SoundFx.listen] убран: звучало два
     *  сигнала подряд, системный и наш.
     *
     *  Системное окно осталось запасным путём: своего распознавателя на
     *  устройстве нет или не дали микрофон. Распознанное слово подставляется
     *  в поле и сразу запускает поиск (см. [applyVoiceWord]). */
    private fun startVoiceSearch() {
        if (book == null) return
        // Чтение мешало бы распознаванию — ставим на паузу, фокус держим.
        if (playing) pausePlayback(keepFocus = true)
        hideKeyboard()
        // msg6179: любой вход в голосовой ввод начинается с тишины — диктор не
        // должен говорить в микрофон (кнопка-микрофон в панели, долгое нажатие 🔍).
        A11y.hush(this)
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            startDialogRecognition()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startOwnRecognition()
            return
        }
        // Разрешения нет — просим один раз (без него микрофон не открыть).
        Diag.log(this, "voice", "прошу разрешение на микрофон")
        askMicPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** Настройки распознавания — общие для своего микрофона и системного окна. */
    private fun recognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            // Язык — системный: владелец говорит на языке телефона.
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

    /** Свой распознаватель (msg6270): микрофон внутри приложения.
     *
     *  msg6308: открываем микрофон сразу, без ожидания тишины. Ожидание
     *  (msg6288) задумывалось против речи диктора, но держало микрофон до 3,5 с:
     *  поток доступности числится активным и когда диктор молчит, так что
     *  владелец ждал сигнала несколько секунд. Молчание кнопок даёт не оно, а
     *  [A11y.muteLongClickAnnouncement] — она и осталась. */
    private fun startOwnRecognition() {
        endRecognition()
        voiceFinished = false
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull()
        if (r == null) {
            startDialogRecognition()
            return
        }
        voiceRecognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                // Микрофон реально слушает — только теперь зовём говорить.
                // Диктор мог начать озвучку уже после нажатия — гасим ещё раз,
                // чтобы его голос не попал в открытый микрофон.
                // Своего сигнала здесь нет намеренно (msg6404): распознаватель
                // подаёт свой, и два подряд звучали как сбой.
                // 0.4.83 (msg7005): зато есть толчок — на беззвучном телефоне
                // системного сигнала не слышно, и начало фразы угадывалось.
                A11y.hush(this@MainActivity)
                Vibra.confirm(this@MainActivity)
                Diag.log(this@MainActivity, "voice", "микрофон слушает")
            }

            override fun onBeginningOfSpeech() {}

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
                Diag.log(this@MainActivity, "voice", if (q == null) "пусто" else "услышал: $q")
                applyVoiceWord(q)
            }

            override fun onError(error: Int) {
                if (voiceFinished) return
                endRecognition()
                Diag.log(this@MainActivity, "voice", "распознавание не вышло, код $error")
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    // Разрешение отобрали на ходу — старый путь ещё работает.
                    startDialogRecognition()
                    return
                }
                applyVoiceWord(null)
            }
        })
        val intent = recognizerIntent().apply {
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
            Diag.log(this, "voice", "старт распознавания упал: ${it.message}")
            endRecognition()
            startDialogRecognition()
        }
    }

    /** Погасить свой распознаватель (новое нажатие, уход из окна).
     *  Флаг [voiceFinished] глушит запоздалые колбэки — cancel() дёргает
     *  onError. destroy() следом сгоряча не зовём: часть движков на это
     *  ругается, поэтому даём распознавателю договорить с движком. */
    private fun endRecognition() {
        voiceFinished = true
        val r = voiceRecognizer ?: return
        voiceRecognizer = null
        runCatching { r.cancel() }
        binding.root.postDelayed({ runCatching { r.destroy() } }, 300)
    }

    /** Прежний путь: системное окно распознавания. Он же — запасной, когда
     *  своего распознавателя нет или не дали микрофон. */
    private fun startDialogRecognition() {
        endRecognition()
        val intent = recognizerIntent().apply {
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.search_voice_prompt))
        }
        try {
            askVoiceRecognition.launch(intent)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.search_voice_unavailable))
        }
    }

    /** Распознанное слово — в поле поиска, и сразу искать. null — не расслышали
     *  (или движок не смог): об этом честно говорим, поиск не запускаем. */
    private fun applyVoiceWord(word: String?) {
        if (word == null) {
            binding.sentenceList.showStatus(getString(R.string.search_voice_retry))
            return
        }
        if (book == null) return
        // Панель показываем с распознанным словом в поле; клавиатуру после
        // диктовки не открываем — слово уже введено.
        openSearchPanel(focusField = false)
        binding.etSearch.setText(word)
        binding.etSearch.setSelection(word.length)
        runSearch(word)
    }

    // 30.09.2026: прежний onActivityResult для системного окна распознавания убран
    // вместе с устаревшим startActivityForResult — ответ приходит в askVoiceRecognition.

    // ---------------- Закладки ----------------

    private data class Bm(val chapter: Int, val sentence: Int, val label: String)

    /** Храним закладки отдельно для каждой книги (по её uri), JSON-списком. */
    private fun bookmarksKey(): String {
        val u = currentUri ?: return ""
        return "bookmarks_" + u
    }

    private fun loadBookmarks(): MutableList<Bm> {
        val key = bookmarksKey()
        if (key.isEmpty()) return mutableListOf()
        val raw = prefs.getString(key, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                Bm(o.getInt("ch"), o.getInt("s"), o.getString("t"))
            }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun saveBookmarks(list: List<Bm>) {
        val key = bookmarksKey()
        if (key.isEmpty()) return
        val arr = JSONArray()
        for (b in list) arr.put(JSONObject().put("ch", b.chapter).put("s", b.sentence).put("t", b.label))
        prefs.edit { putString(key, arr.toString()) }
    }

    private fun findBookmark(list: List<Bm>, ch: Int, s: Int): Bm? =
        list.firstOrNull { it.chapter == ch && it.sentence == s }

    private fun currentSentenceText(): String {
        val bk = book ?: return ""
        val cur = bk.chapters.getOrNull(chapterIdx)?.sentences ?: return ""
        if (cur.isEmpty()) return ""
        return cur[sentenceIdx.coerceIn(0, cur.lastIndex)].text.replace(Regex("\\s+"), " ").trim()
    }

    /** Имя новой закладки по умолчанию — слова предложения, где стоит курсор.
     *  Длинные обрезаем по границе слова, чтобы имя не превращалось в простыню. */
    private fun defaultBookmarkLabel(): String {
        val t = currentSentenceText()
        if (t.length <= 120) return t
        val cut = t.substring(0, 120)
        val sp = cut.lastIndexOf(' ')
        return (if (sp > 40) cut.substring(0, sp) else cut) + "…"
    }

    /** Короткое нажатие «Закладки»: список закладок книги — выбор переходит к
     *  месту (и, если включено в настройках, сразу читает оттуда). */
    private fun onBookmarkClick() {
        showBookmarksList(loadBookmarks())
    }

    /** Долгое нажатие «Закладки»: сразу создать закладку на текущем месте с
     *  автоименем — без диалога. Если на этом месте закладка уже есть — ничего
     *  не создаём, только подсказка (удаление — в списке закладок). */
    private fun onBookmarkLongClick() {
        val bk = book ?: return
        val cur = bk.chapters.getOrNull(chapterIdx)?.sentences ?: return
        if (cur.isEmpty()) return
        val s = sentenceIdx.coerceIn(0, cur.lastIndex)
        val list = loadBookmarks()
        if (findBookmark(list, chapterIdx, s) != null) {
            toast(getString(R.string.bm_existing_title))
            return
        }
        list.add(Bm(chapterIdx, s, defaultBookmarkLabel()))
        saveBookmarks(list)
        toast(getString(R.string.bm_created))
        Vibra.confirm(this)
    }

    /** Список закладок книги: у каждой строки слева — переход к месту (и, если
     *  включено в настройках, авто-старт чтения оттуда), справа — «Убрать».
     *  Долгое нажатие на строку — действия с закладкой (#103): поделиться или
     *  переименовать. */
    private fun showBookmarksList(initial: List<Bm>) {
        val list = initial.toMutableList()
        if (list.isEmpty()) {
            toast(getString(R.string.bm_none))
            return
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(4f), dp2px(8f), dp2px(4f), dp2px(8f))
        }
        scroll.addView(content)
        var dialog: androidx.appcompat.app.AlertDialog? = null

        fun jump(bm: Bm) {
            pushPlace() // #101: переход по закладке — явный переход
            goTo(bm.chapter, bm.sentence)
            announcePosition()
            // Выбранная закладка сразу начинает читаться (если включено в
            // настройках, KEY_BM_PLAY) — как выбор главы в оглавлении.
            // Когда чтение шло, goTo уже продолжает с места закладки;
            // стояло на паузе — запускаем сами (requestStart подождёт
            // неготовый движок и начнёт, когда тот поднимется).
            if (!playing && prefs.getBoolean(KEY_BM_PLAY, true)) requestStart()
        }

        // Долгое нажатие на строку открывает «Действия с закладкой» (#103).
        // Объявлено хелдером до rebuild, сама функция — ниже (чтобы не было
        // перекрёстных ссылок на необъявленные локальные функции).
        var rowActions: (Bm) -> Unit = {}
        // 0.4.83 (msg7003): те же два действия — в меню TalkBack, пункт «Действия», чтобы
        // они достались и тому, кто не может удержать палец. Объявлены так же,
        // хелдерами: функции share/rename стоят ниже rebuild.
        var shareAction: (Bm) -> Unit = {}
        var renameAction: (Bm) -> Unit = {}

        fun rebuild() {
            content.removeAllViews()
            list.forEach { bm ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val go = TextView(this).apply {
                    text = bm.label
                    textSize = 18f
                    setPadding(0, dp2px(10f), dp2px(8f), dp2px(10f))
                    isClickable = true
                    isFocusable = true
                    // msg7003: подсказку про долгое нажатие больше не вписываем в
                    // описание — на каждой строке она удлиняла объявление, а сами
                    // действия теперь лежат в меню «Действия» (setA11yActions ниже).
                    setOnClickListener {
                        jump(bm)
                        dialog?.dismiss()
                    }
                    setOnLongClickListener {
                        rowActions(bm)
                        true
                    }
                    setA11yActions(
                        getString(R.string.bm_share) to { shareAction(bm) },
                        getString(R.string.bm_edit) to { renameAction(bm) },
                    )
                }
                row.addView(go, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val del = TextView(this).apply {
                    text = getString(R.string.bm_remove)
                    // Свой текст — короткое «Убрать», но скринридеру говорим, какую
                    // именно закладку уберёт действие, иначе в списке их не различить.
                    contentDescription = getString(R.string.bm_remove_cd, bm.label)
                    textSize = 16f
                    setTextColor(Palette.DANGER)
                    setPadding(dp2px(10f), dp2px(10f), dp2px(2f), dp2px(10f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        list.removeAll { it.chapter == bm.chapter && it.sentence == bm.sentence }
                        saveBookmarks(list)
                        toast(getString(R.string.bm_removed))
                        Vibra.confirm(this@MainActivity)
                        if (list.isEmpty()) dialog?.dismiss()
                        else rebuild()
                    }
                }
                row.addView(del)
                content.addView(row)
            }
        }

        fun rename(bm: Bm) {
            val field = EditText(this).apply {
                setText(bm.label)
                setSelection(bm.label.length)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.bm_edit_dialog)
                .setView(field)
                .setPositiveButton(R.string.bm_save) { _, _ ->
                    val name = field.text?.toString()?.trim().orEmpty()
                    if (name.isEmpty()) return@setPositiveButton
                    val i = list.indexOfFirst { it.chapter == bm.chapter && it.sentence == bm.sentence }
                    if (i < 0) return@setPositiveButton
                    list[i] = list[i].copy(label = name)
                    saveBookmarks(list)
                    toast(getString(R.string.bm_updated))
                    rebuild()
                }
                .setNegativeButton(R.string.dialog_close, null)
                .show()
        }

        fun share(bm: Bm) {
            val bk = book
            val t = sentenceTextAt(bm.chapter, bm.sentence)
            val bookName = listOfNotNull(
                docDisplayTitle(),
                bk?.author?.takeIf { it.isNotBlank() },
            ).joinToString(" — ")
            val sb = StringBuilder("“").append(if (t.isNotBlank()) t else bm.label).append("”")
            if (bookName.isNotBlank()) sb.append("\n\n").append(bookName)
            shareText(sb.toString())
        }

        fun actions(bm: Bm) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.bm_actions_title)
                .setItems(arrayOf(getString(R.string.bm_share), getString(R.string.bm_edit))) { _, which ->
                    when (which) {
                        0 -> share(bm)
                        1 -> rename(bm)
                    }
                }
                .setNegativeButton(R.string.dialog_close, null)
                .show()
        }
        rowActions = { actions(it) }
        shareAction = { share(it) }
        renameAction = { rename(it) }

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bm_list_title)
            .setView(scroll)
            .setNegativeButton(R.string.dialog_close, null)
            .create()
        rebuild()
        dialog.show()
    }

    // ---------------- #101: «⋮ Ещё» — вернуться на прежнее место ----------------

    /** Запомнить текущее место перед явным переходом (глава по кнопке/жесту,
     *  оглавление, поиск, закладка, перемотка). На обычном последовательном
     *  чтении история не копится. Хранится ~10 последних, живёт только пока
     *  открыта эта книга. */
    private fun pushPlace() {
        // 20.12.2026: прежний Early-return по KEY_UI_MORE убран вместе с самой
        // галочкой — кнопка «Ещё» видна всегда, значит и история переходов копится
        // всегда (иначе у тех, кто её когда-то снял, «Действия» молчали бы навечно).
        if (book == null) return
        val top = backStack.peekLast()
        if (top != null && top.chapter == chapterIdx && top.sentence == sentenceIdx) return
        backStack.addLast(Place(chapterIdx, sentenceIdx))
        while (backStack.size > 10) backStack.removeFirst()
    }

    private fun showMoreDialog() {
        if (book == null) return
        // msg2375: «Отметить дочитанной» ушло с экрана в это меню — пункт
        // переключается по текущему статусу книги (читаю/дочитана). Выход —
        // всегда последним (msg1278).
        val u = currentUri
        val finished = u != null &&
            BookStore.byUri(this, u)?.status == BookRecord.STATUS_FINISHED
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add(getString(R.string.go_library) to { startLibrary() })   // msg1176/1179: из шапки → «⋮»
        // msg4464 (тестер @TifloMir через Сергея): из открытой книги хочется
        // сразу прыгнуть в сетевые библиотеки, без захода на полку. Пункт стоит
        // рядом с «Библиотека» — там же, где глаз ищет книжные места.
        actions.add(getString(R.string.catalog_title) to {
            startActivity(Intent(this, CatalogWindowActivity::class.java))
        })
        // 30.10.2026, просьба Сержа: «убери „вернуться на предыдущее место“ — я не
        // понимаю, что оно делает». Пункта в меню больше нет; возврат на прежнее
        // место (см. [backStack]) при этом продолжает копиться — вернуть пункт
        // стоит одной строки.
        actions.add(getString(
            if (finished) R.string.status_reading_toggle else R.string.status_finished_toggle
        ) to { toggleStatus() })
        // msg2567: таймер сна — пункт-переключатель. Подпись показывает режим,
        // клик открывает окно таймера (см. openSleepTimerWindow).
        actions.add(sleepTimerMenuLabel() to { openSleepTimerWindow() })
        // 29.10.2026, просьба Сержа: «очень много пунктов меню плодится» — всё,
        // что нужно редко, живёт в подменю «Другое» ([showExtraDialog]): Цитаты,
        // добавление замены в словарь, разбор книги, панель быстрого доступа и
        // закрепление. В главном меню остаётся то, куда ходят каждый день.
        actions.add(getString(R.string.reader_more_extra) to { showExtraDialog() })
        // msg2762: «Голос чтения» убран из меню — дубль кнопки «Голос» нижнего ряда.
        // msg4693: «Настройки» — прямо перед «Выходом», как в остальных меню.
        actions.add(getString(R.string.settings_btn) to { startSettingsTab() })
        actions.add(getString(R.string.app_exit) to { exitApp() })  // msg1278: последним.
        showActionsDialog(actions)
    }

    /** Показать пункты окном-списком — общее для меню «⋮» и его подменю. */
    private fun showActionsDialog(actions: List<Pair<String, () -> Unit>>) {
        MaterialAlertDialogBuilder(this)
            // msg1687: заголовок «Действия» убран — звучал пунктом, но не нажимался.
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()  // msg1687: без «Закрыть» — меню гасит системный «назад».
    }

    /** Подменю «Другое» в меню «⋮» читалки (29.10.2026).
     *
     *  Зачем: в главном меню стало двенадцать пунктов, и Серж сказал прямо —
     *  «очень много пунктов плодится, помести лишние в подменю». Здесь то, за чем
     *  ходят время от времени: цитаты, замена в словарь произношения (пункт
     *  открывает окно правила с текстом ЧИТАЕМОГО предложения — слова выбираются
     *  флажками, диктовать заново не надо), разбор книги, панель быстрого доступа
     *  и закрепление книги.
     *
     *  Заголовок «Другое» ставим намеренно: с экранным диктором человек должен
     *  слышать, что это шаг глубже, а не другое меню. */
    private fun showExtraDialog() {
        if (book == null) return
        val u = currentUri
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions.add(getString(R.string.quotes_title) to {  // 0.3.44 (msg1092): Цитаты из читалки
            startActivity(Intent(this, QuotesActivity::class.java))
        })
        // 29.10.2026 (просьба Сержа: «чтобы добавить замену, надо несколько
        // переходов делать»). Словарь произношения живёт за тремя дверями
        // (Настройки → Голос → Словарь → Добавить), а нужен он чаще всего ЗДЕСЬ:
        // человек слышит неверно прочитанное слово прямо в книге. Пункт открывает
        // то же окно правила, но сразу с текстом читаемого предложения — из него
        // приложение предлагает слова флажками, диктовать заново не надо.
        actions.add(getString(R.string.reader_dict_add) to { openDictForSentence(chapterIdx, sentenceIdx) })
        // 15.10.2026 (решение Сержа): разбор книги — ОДНИМ пунктом, а внутри
        // подменю: в самом меню «⋮» три новых пункта были бы нагромождением.
        // Живёт только здесь: в меню предложения (TalkBack «Действия») и на полке
        // этих ручек нет — они про книгу, а не про предложение и не про полку.
        actions.add(getString(R.string.reader_parse_menu) to { showParseDialog() })
        // msg3081+: панель быстрого доступа (пять ячеек недавних/закреплённых книг)
        // и закрепление открытой книги. Показ/скрытие — переключатель; пункт пина
        // меняется по тому, закреплена ли текущая книга.
        actions.add(
            (if (quickPanelVisible()) getString(R.string.quick_hide) else getString(R.string.quick_show))
                to { toggleQuickPanel() }
        )
        if (u != null) {
            val pinnedIndex = quickPinnedIndex(u)
            if (pinnedIndex == null) {
                actions.add(getString(R.string.quick_pin_this) to { pinCurrentBook() })
            } else {
                actions.add(getString(R.string.quick_unpin_this) to {
                    setQuickPin(pinnedIndex, null)
                    rebuildQuickPanel()
                    binding.sentenceList.showStatus(getString(R.string.quick_unpinned))
                })
            }
        }
        Diag.log(this, "nav", "меню читалки: подменю «Другое», пунктов ${actions.size}")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reader_more_extra)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()
    }

    /**
     * Окно «Разбор книги» из меню «⋮» читалки (15.10.2026; переделано
     * 16.10.2026 и ещё раз 17.10.2026).
     *
     * ЧТО ЭТО. ОДИН переключатель с двумя положениями, а не два действия.
     * Прежде были две кнопки — «Разобрать книгу заново» и «Вернуть как в файле», —
     * и Серж справедливо спросил: зачем «разобрать заново», если книга и так
     * разобрана? Кнопки выглядели как два разных действия, хотя книга всегда
     * стоит в одном из двух положений. Цифр нет намеренно (решение Сержа
     * 15.10.2026 — числа уходят в журнал).
     *
     * ПОЧЕМУ ТЕПЕРЬ РАДИОКНОПКИ, А НЕ СПИСОК ОКНА (17.10.2026, жалоба Сержа:
     * «в пункте „Разбор книги“ нет никаких кликабельных элементов… там просто
     * описание, что книга разбирается по правилам или не по правилам»). Окно было
     * ЕДИНСТВЕННЫМ местом в приложении, где длинная поясняющая строка стояла в
     * ОДНОМ окне со списком выбора: при крупном шрифте пояснение забирало высоту,
     * списку оставался край экрана или нулевая высота, и диктору было нечего
     * нажимать — человек слышал только заголовок и описание. Теперь выбор — свои
     * строки-радиокнопки (`RadioGroup`): диктор читает их как «переключатель,
     * выбрано», оба положения названы словами, а отметка «сейчас так» стоит прямо
     * в подписи ТЕКУЩЕГО положения. Пояснение — одна короткая строка, полный текст
     * говорится по касанию (`reader_parse_hint`), а не занимает окно.
     *
     * ПОЧЕМУ НЕ ГАЛОЧКА И НЕ ТУМБЛЕР (вопрос Сержа 17.10.2026). Галочка значит
     * «включено/выключено» НЕЗАВИСИМО от других — здесь же выбор одного из двух
     * равноправных положений; тумблер говорит «включено», но не говорит, что стоит
     * вместо этого. Радиокнопка называет оба положения и показывает выбранное.
     *
     * Если человек выбрал положение, в котором книга уже стоит, пересобирать
     * нечего, но и молчать нельзя — говорим «Так уже и читается»: пустое нажатие
     * без ответа и было причиной вопроса.
     */
    private fun showParseDialog() {
        val u = currentUri ?: return
        val mode = ParsePrefs.modeForBook(this, u)

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        column.addView(group, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        var dlg: Dialog? = null
        // Порядок положений постоянный: правила сверху, «как в файле» снизу.
        val rows = listOf(
            ParsePrefs.MODE_RULES to getString(R.string.reader_parse_opt_rules),
            ParsePrefs.MODE_FILE to getString(R.string.reader_parse_opt_file),
        )
        for ((rowMode, label) in rows) {
            val now = rowMode == mode
            val radio = RadioButton(this).apply {
                text = if (now) getString(R.string.reader_parse_now, label) else label
                textSize = 17f
                isChecked = now
                isClickable = true
                setPadding(dp2px(4f), dp2px(8f), dp2px(4f), dp2px(8f))
                setOnClickListener {
                    dlg?.dismiss()
                    if (now) {
                        binding.tvHeader.showStatus(
                            getString(R.string.reader_parse_same)
                        )
                    } else {
                        reparseCurrentBook(u, asFile = rowMode == ParsePrefs.MODE_FILE)
                    }
                }
            }
            group.addView(radio, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }

        // Короткая подсказка. Она НАЖИМАЕМАЯ, а не пассивный текст: в окне, где
        // диктор садится на кнопки, пассивную строку он пропускает (урок окна
        // «Информация о книге», 09.10.2026). Касание говорит пояснение целиком.
        val meaning = TextView(this).apply {
            text = getString(R.string.reader_parse_short)
            textSize = 15f
            setTextColor(Palette.DIM)
            setPadding(dp2px(8f), dp2px(10f), dp2px(8f), dp2px(4f))
            isClickable = true
            isFocusable = true
            setOnClickListener { showStatus(getString(R.string.reader_parse_hint)) }
        }
        ViewCompat.setScreenReaderFocusable(meaning, true)
        column.addView(meaning, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.reader_parse_title, ParsePrefs.modeWord(this, mode)))
            .setView(column)
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg?.show()
        // Диктора ставим на СТРОКУ ТЕКУЩЕГО положения, а не на заголовок окна:
        // тогда первое, что человек слышит после открытия, — «переключатель,
        // выбрано» с названием положения, и сразу понятно, где он и что менять.
        // Задержка нужна, чтобы окно показалось и диктор отпустил меню «⋮».
        val checkedRow = group.getChildAt(if (mode == ParsePrefs.MODE_RULES) 0 else 1)
        checkedRow?.postDelayed({
            if (dlg?.isShowing == true && checkedRow.isShown) TabNav.a11yFocus(checkedRow)
        }, 500)
        Diag.log(this, "ui", "окно разбора книги: сейчас ${ParsePrefs.modeWord(this, mode)}")
    }

    /**
     * Пересобрать открытую книгу под выбранное положение переключателя: поставить
     * книге свою отметку и выбросить разобранный текст из кэша, после чего книга
     * открывается заново ТЕМ ЖЕ МЕСТОМ.
     *
     * Почему без выброса кэша нельзя: текст книги берётся из кэша разбора
     * ([BookCache]), поэтому смена настройки без сброса записи ничего бы не
     * изменила — человек нажал бы и услышал прежнее чтение (тот же урок, что с
     * галочками PDF в 253i). Место чтения при этом не сбивается: открываем ту же
     * главу и то же предложение.
     */
    private fun reparseCurrentBook(uri: String, asFile: Boolean) {
        ParsePrefs.setModeForBook(
            this, uri,
            if (asFile) ParsePrefs.MODE_FILE else ParsePrefs.MODE_RULES,
        )
        runCatching { BookCache.remove(this, uri.toUri()) }
        Diag.log(
            this, "ui",
            if (asFile) "разбор книги: читаю как в файле" else "разбор книги: разбираю по правилам",
        )
        binding.tvHeader.showStatus(
            getString(if (asFile) R.string.reader_parse_revert_done else R.string.reader_parse_again_doing)
        )
        openBook(uri.toUri(), chapterIdx, sentenceIdx)
    }

    // ---------------- msg3081+: панель быстрого доступа (пять кнопок-ячеек) ----------------

    /** Одна ячейка панели: uri книги в ней (null — свободна) и закреплена ли она.
     *  Свободные ячейки заняты недавними книгами из библиотеки — той же выборкой
     *  (BookStore.recent по lastOpenedAt), что меню долгого нажатия «Открыть книгу»
     *  в Библиотеке. */
    private data class QuickCell(val uri: String?, val title: String?, val pinned: Boolean)

    /** Последняя сборка панели — клики по кнопкам берут отсюда uri/закрепление. */
    private var quickCells: List<QuickCell> = emptyList()

    private val quickButtons: List<Button>
        get() = listOf(
            binding.btnQuick0, binding.btnQuick1, binding.btnQuick2,
            binding.btnQuick3, binding.btnQuick4,
        )

    private fun installQuickPanelHandlers() {
        val buttons = quickButtons
        for (i in buttons.indices) {
            buttons[i].setOnClickListener { onQuickClick(i) }
            buttons[i].setOnLongClickListener {
                onQuickLongClick(i)
                true
            }
        }
    }

    private fun quickPanelVisible(): Boolean = prefs.getBoolean(KEY_QUICK_PANEL, false)

    private fun setQuickPanelVisible(v: Boolean) {
        prefs.edit { putBoolean(KEY_QUICK_PANEL, v) }
    }

    private fun quickPinUri(i: Int): String? = prefs.getString(KEY_QUICK_PIN + i, null)

    private fun setQuickPin(i: Int, uri: String?) {
        prefs.edit { putString(KEY_QUICK_PIN + i, uri) }
    }

    /** На какой кнопке закреплена книга (или null — не закреплена). */
    private fun quickPinnedIndex(uri: String): Int? =
        (0..4).firstOrNull { quickPinUri(it) == uri }

    /** Пункт ⋮-меню «Показать панель книг» / «Скрыть панель книг». */
    private fun toggleQuickPanel() {
        val show = !quickPanelVisible()
        setQuickPanelVisible(show)
        if (show) {
            if (!rebuildQuickPanel()) {
                binding.sentenceList.showStatus(getString(R.string.quick_empty))
            } else {
                binding.sentenceList.showStatus(getString(R.string.quick_panel_cd))
            }
        } else {
            binding.quickPanel.visibility = View.GONE
            binding.sentenceList.showStatus(getString(R.string.quick_hide))
        }
    }

    /** Пересобрать ячейки панели и применить её видимость. true — панель показана
     *  (в ней есть хоть одна книга); false — панель пуста и скрыта. */
    private fun rebuildQuickPanel(): Boolean {
        if (!quickPanelVisible()) {
            binding.quickPanel.visibility = View.GONE
            return false
        }
        val cur = currentUri
        // Пины: закреплённые книги намертво на своих местах. Книга пропала из
        // библиотеки (удалена) — пин теряет смысл, снимаем сами.
        val pins = arrayOfNulls<String>(5)
        val pinnedUris = HashSet<String>()
        for (i in 0 until 5) {
            val pu = quickPinUri(i)
            if (pu == null) continue
            if (BookStore.byUri(this, pu) == null) {
                setQuickPin(i, null)
                continue
            }
            pins[i] = pu
            pinnedUris.add(pu)
        }
        // Недавние заполняют свободные ячейки слева направо по свежести.
        // Исключаем закреплённых (они на своих местах) и книгу, открытую сейчас.
        val recents = BookStore.recent(this, null, 20)
            .filter { it.uri != cur && it.uri !in pinnedUris }
        val cells = ArrayList<QuickCell>(5)
        val ri = recents.iterator()
        for (i in 0 until 5) {
            val pu = pins[i]
            if (pu != null) {
                val rec = BookStore.byUri(this, pu)
                cells.add(QuickCell(pu, rec?.displayTitle, true))
            } else {
                val r = if (ri.hasNext()) ri.next() else null
                cells.add(QuickCell(r?.uri, r?.displayTitle, false))
            }
        }
        quickCells = cells
        val buttons = quickButtons
        var any = false
        for (i in 0 until 5) {
            val cell = cells[i]
            val btn = buttons[i]
            if (cell.uri == null) {
                // Пустая ячейка: место держит, но фокус и клики не занимает.
                btn.visibility = View.INVISIBLE
                continue
            }
            any = true
            val title = cell.title ?: "?"
            btn.visibility = View.VISIBLE
            btn.text = getString(R.string.quick_access_button_number, i + 1)
            // msg3146: озвучиваем ячейку названием книги — без служебного префикса
            // «Быстрый доступ, кнопка N» (скринридер и так сообщает, что это кнопка).
            // msg3170: но у закреплённой книги признак «закреплено» обязан остаться —
            // без него не понять, какая кнопка держит книгу намертво.
            btn.contentDescription = if (cell.pinned) {
                getString(R.string.quick_pinned_cd, title)
            } else {
                title
            }
        }
        binding.quickPanel.visibility = if (any) View.VISIBLE else View.GONE
        return any
    }

    /** Клик по ячейке — переключиться на её книгу, продолжив с сохранённого места. */
    private fun onQuickClick(index: Int) {
        if (index >= quickCells.size) return
        val cell = quickCells[index]
        val uri = cell.uri ?: return
        if (uri == currentUri) {
            binding.sentenceList.showStatus(getString(R.string.quick_already_open))
            return
        }
        if (book == null) return
        switchToBook(uri)
    }

    private fun switchToBook(uri: String) {
        // Фиксируем место уходящей книги в её записи — иначе движок без окна
        // держит его только в prefs, и после переключения место потеряется.
        if (book != null) ReaderEngine.savePosition()
        val rec = BookStore.byUri(this, uri)
        openBook(
            uri.toUri(),
            rec?.chapter ?: 0,
            rec?.sentence ?: 0,
            rewindOnOpen = (rec?.lastOpenedAt ?: 0L) > 0L,
        )
    }

    /** Долгий клик по ячейке: книга не закреплена — закрепить за этой кнопкой,
     *  закреплена — снять. Симметрично и предсказуемо (msg3114/3118). */
    private fun onQuickLongClick(index: Int) {
        if (index >= quickCells.size) return
        val cell = quickCells[index]
        val uri = cell.uri ?: return
        if (cell.pinned) {
            setQuickPin(index, null)
            rebuildQuickPanel()
            binding.sentenceList.showStatus(getString(R.string.quick_unpinned))
        } else {
            // Та же книга уже закреплена за другой кнопкой — снять старый пин,
            // чтобы книги не было в двух ячейках разом.
            quickPinnedIndex(uri)?.let { setQuickPin(it, null) }
            setQuickPin(index, uri)
            rebuildQuickPanel()
            binding.sentenceList.showStatus(getString(R.string.quick_pinned_to, index + 1))
        }
    }

    /** ⋮-меню: закрепить открытую книгу в первой свободной ячейке (слева). */
    private fun pinCurrentBook() {
        val u = currentUri ?: return
        if (quickPinnedIndex(u) != null) return
        val free = (0..4).firstOrNull { quickPinUri(it) == null }
        if (free == null) {
            toast(getString(R.string.quick_full))
            return
        }
        setQuickPin(free, u)
        rebuildQuickPanel()
        binding.sentenceList.showStatus(getString(R.string.quick_pinned_to, free + 1))
    }

    /** msg2567: подпись пункта «Таймер сна» в ⋮-меню читалки. Показывает
     *  активный режим: «Таймер сна: N минут» / «Таймер сна: до конца главы»;
     *  таймера нет — просто «Таймер сна». */
    private fun sleepTimerMenuLabel(): String = when (ReaderEngine.sleepMode) {
        ReaderEngine.SLEEP_MINUTES -> getString(
            R.string.sleep_menu_active,
            getString(R.string.sleep_min, ReaderEngine.sleepMinutes)
        )
        ReaderEngine.SLEEP_CHAPTER -> getString(R.string.sleep_menu_chapter_active)
        else -> getString(R.string.sleep_menu)
    }

    /** msg2695/2699: долгое нажатие «▶». Действие из настройки play_long
     *  (раздел «Управление»): по умолчанию — таймер сна. */
    private fun onPlayPauseLongClick() {
        when (prefs.getString(KEY_PLAY_LONG, PLAY_LONG_SLEEP)) {
            PLAY_LONG_SLEEP -> openSleepTimerWindow()
            // PLAY_LONG_OFF — ничего не делаем; событие уже съедено слушателем.
        }
    }

    /** msg4993: выбор таймера сна — теперь ОКНОМ, а не диалогом (msg4981).
     *
     *  Диалог умел только «выбрать время»: ни активного режима с остатком, ни
     *  пути к настройкам жестов и сигнала он не показывал. В окне тот же выбор
     *  плюс строка «Настройки таймера» — жесты, чувствительность, сигнал и
     *  проверки без ожидания. Таймер по-прежнему живёт в движке и работает при
     *  погашенном экране (см. ReaderEngine.setSleepTimerMinutes). */
    private fun openSleepTimerWindow() {
        startActivity(Intent(this, SleepTimerWindowActivity::class.java))
    }

    /** msg1278: «Выход из приложения». Если звучит чтение — гасим (сохраняет
     *  место и снимает фокус). finishAffinity закрывает и библиотеку под нами;
     *  в onDestroy уже штатно гасятся MediaSessionService и player. */
    private fun exitApp() {
        if (playing) pausePlayback(keepFocus = false)
        savePosition()
        // msg1770: TabNav.exitApp — finishAffinity + гасит процесс. Иначе процесс
        // жив, повторный запуск «возвращается» в живой сеанс, и холодный старт
        // в последней книге не наступает.
        TabNav.exitApp(this)
    }

    /** Возврат на прежнее место из меню убран (30.10.2026, просьба Сержа: «убери
     *  „вернуться на предыдущее место“ — я не понимаю, что оно делает»). История
     *  переходов ([backStack]) на всякий случай остаётся: она дешёвая, и вернуть
     *  пункт — это одна строка в [showMoreDialog]. */

    // ---------------- #102: свой голос и скорость для книги ----------------

    private fun currentBookRecord(): BookRecord? {
        val u = currentUri ?: return null
        return BookStore.byUri(this, u)
    }

    /** НАЗВАНИЕ ИЗ КНИГИ ВМЕСТО ИМЕНИ ФАЙЛА (16.10.2026, сборка 264x).
     *
     *  У многих PDF в метаданных названия нет вовсе, и книга стояла на полке под
     *  именем файла — «Chel_i_mir_5kl_Lopuh_rus_2022». Разбор уже достал настоящее
     *  название с титульного листа ([PdfParser.guessTitle]); здесь переписываем
     *  запись полки, но ТОЛЬКО если в ней стоит имя файла или ничего: своё
     *  «название для полки» ([BookRecord.customTitle]) и чужие названия не
     *  трогаем — человек мог назвать книгу сам. */
    private fun fixShelfTitleFromDoc(doc: BookDocument) {
        val t = doc.title?.trim().orEmpty()
        if (t.isEmpty()) return
        val u = currentUri ?: return
        val rec = runCatching { BookStore.byUri(this, u) }.getOrNull() ?: return
        if (!rec.customTitle.isNullOrBlank()) return
        val cur = rec.title?.trim().orEmpty()
        if (cur.isNotEmpty() && !cur.equals(rec.name.trim(), ignoreCase = true)) return
        if (cur == t) return
        runCatching { BookStore.upsert(this, rec.copy(title = t)) }
        Diag.log(this, "activity", "название книги из файла: «$t» (было «$cur»)")
    }

    /** Сохранить запомненное для книги (движок/голос/скорость) в её запись и
     *  обновить локальные зеркала. null в поле — значит «своего нет». */
    private fun savePerBook(engine: String?, voice: String?, speed: Float?) {
        val rec = currentBookRecord() ?: return
        BookStore.upsert(this, rec.copy(voiceEngine = engine, voice = voice, voiceSpeed = speed))
        perBookEngine = engine
        perBookVoice = voice
        perBookSpeed = speed
    }

    /** При открытии книги: применить запомненный голос/скорость (#102).
     *  Логика каскада и ожидания готовности синтеза — в движке. */
    private fun applyBookVoiceAtOpen() = ReaderEngine.applyBookVoiceAtOpen()

    // ——— Язык книги (29.10.2026) ———

    /** Спросить про язык этой книги ОДИН раз. Возвращает true, если показали
     *  вопрос: тогда автоматическое чтение не начинаем — сначала ответ, иначе
     *  первая фраза прозвучит прежним голосом.
     *
     *  Что делаем: [BookLang] смотрит буквы текста и говорит, русский он,
     *  украинский или белорусский. Совпал с языком нынешнего голоса — молчим.
     *  Не совпал, и у движка есть голос этого языка — спрашиваем словами. Сами не
     *  переключаем: на смешанной или короткой книге возможна ошибка, а голос —
     *  штука слышимая, пусть решает человек.
     *
     *  Про книгу помним ответ навсегда ([BookLang.remember]): второй раз не
     *  спрашиваем ни при повторном открытии, ни после перезапуска. */
    private fun askBookLanguage(doc: BookDocument): Boolean {
        val uri = currentUri ?: return false
        if (BookLang.asked(this, uri) != null) return false
        val lang = BookLang.detect(doc) ?: return false
        val voiceLang = VoicePick.langOf(player.voices, prefs.getString(KEY_VOICE, null))
            ?: prefs.getString(KEY_VOICE_LANG, null)
        if (BookLang.sameLang(lang, voiceLang)) return false
        // 29.10.2026, просьба Сержа: «русский всегда основной — на русскую книгу не
        // спрашивать, а на белорусскую спрашивать». Основной язык — язык СИСТЕМЫ
        // (у него это русский). Если книга на основном языке, просто ставим голос
        // этого языка и молчим: русская книга не должна спрашивать разрешения
        // вернуться на русский после белорусской.
        val voices = player.voices.filter { BookLang.sameLang(lang, VoicePick.codeOf(it)) }
        if (BookLang.sameLang(lang, BookLang.preferred(this, player.voices))) {
            voices.firstOrNull()?.let { v ->
                Diag.log(
                    this, "tts",
                    "язык книги: $lang — основной язык, ставлю голос ${v.name} без вопроса"
                )
                switchToVoiceOfLang(v)
            }
            BookLang.remember(this, uri, lang)
            return false
        }
        // Голоса этого языка у движка нет — предлагать нечего, и запоминаем это
        // как «спросили»: иначе вопрос всплывал бы при каждом открытии.
        if (voices.isEmpty()) {
            Diag.log(
                this, "tts",
                "язык книги: похоже на $lang, но у движка такого голоса нет — не спрашиваю"
            )
            BookLang.remember(this, uri, lang)
            return false
        }
        Diag.log(
            this, "tts",
            "язык книги: похоже на $lang, голос сейчас ${voiceLang ?: "не назван"} — спрашиваю"
        )
        // 29.10.2026: пока висит вопрос, название книги не говорим (оно перебивало
        // вопрос — жалоба Сержа). Отложенное название скажет [startAfterLangAsk].
        langAskPending = true
        MaterialAlertDialogBuilder(this)
            .setTitle("Похоже, книга на ${BookLang.nameIn(lang)}")
            .setMessage("Поставить ${BookLang.nameOf(lang)} голос?")
            .setPositiveButton("Поставить") { _, _ ->
                BookLang.remember(this, uri, lang)
                switchToVoiceOfLang(voices.first())
                startAfterLangAsk()
            }
            .setNegativeButton("Оставить как есть") { _, _ ->
                BookLang.remember(this, uri, lang)
                startAfterLangAsk()
            }
            .setNeutralButton("Не спрашивать про эту книгу") { _, _ ->
                BookLang.remember(this, uri, null, silent = true)
                startAfterLangAsk()
            }
            .setOnCancelListener { startAfterLangAsk() }
            .show()
        return true
    }

    /** Поставить голос выбранного языка и сказать об этом словами: человек не
     *  видит, ЧТО он только что услышал, а смена голоса должна быть слышна. */
    private fun switchToVoiceOfLang(v: android.speech.tts.Voice) {
        val name = v.name
        voiceName = name
        prefs.edit {
                putString(KEY_VOICE, name)
                .putString(KEY_VOICE_LANG, VoicePick.codeOf(v))
            }
        player.selectVoice(name)
        Diag.log(this, "tts", "язык книги: поставил голос ${VoicePick.voiceLabel(v)}")
        binding.tvHeader.showStatus("Голос: ${VoicePick.voiceLabel(v)}")
    }

    /** Ответ на вопрос о языке получен — продолжаем, как начали бы без вопроса. */
    private fun startAfterLangAsk() {
        langAskPending = false
        // 29.10.2026: название книги, отложенное на время вопроса (см. место, где
        // книга догрузилась). Говорим его СЕЙЧАС, после ответа, и только потом (с
        // паузой на проговаривание) начинаем чтение — иначе речь чтения снова
        // перебила бы диктора.
        val title = titleAfterLangAsk
        titleAfterLangAsk = null
        if (!title.isNullOrBlank()) {
            setReaderHeader(title, book?.author)
            binding.tvHeader.showStatus(title)
        }
        if (!prefs.getBoolean(KEY_AUTO_START, true)) return
        if (isFinishing || book == null || playing) return
        // 29.10.2026, жалоба Сержа «открываю белорусскую книгу — не дочитывает/
        // обрывается». После ответа «Поставить» мы СМЕНИЛИ ГОЛОС, а смена голоса
        // перезапускает движок: [ReaderEngine.requestStart] в этот момент видел
        // «движок не готов», переспрашивал его и молча сдавался, так что чтение не
        // начиналось вовсе. Ждём готовности движка и голосов, и только потом
        // стартуем.
        binding.tvHeader.postDelayed({
            if (isFinishing || book == null || playing) return@postDelayed
            ReaderEngine.whenVoicesReady {
                if (isFinishing || book == null || playing) return@whenVoicesReady
                maybeAutoStart()
            }
        }, if (title.isNullOrBlank()) 0L else TITLE_BEFORE_READING_MS)
    }

    /** Диалог «Голос и речь» закрыт с включённой галочкой — зафиксировать
     *  текущие движок/голос/скорость как свои для этой книги. */
    private fun persistPerBookProfile() {
        if (book == null) return
        val rec = currentBookRecord() ?: return
        // msg3550: пустой список голосов — это «ещё не знаю», а не «голоса нет».
        // Раньше галочка, закрытая в такой момент, записывала книге голос null —
        // свой голос книги затирался насовсем.
        val list = player.voices
        val vce = voiceName?.takeIf { player.isReady && list.any { v -> v.name == it } }
            ?: rec.voice.takeIf { list.isEmpty() }
        // 17.11.2026, жалоба тестера через Сержа: она закрыла панель «Голос и
        // речь» после того, как лестница отказов сама подставила другой движок
        // или голос, — и книга ЗАПОМНИЛА подмену. Ей это слышно как
        // «синтезатор вылетел и заменился». Подмену не пишем: остаётся то, что
        // было записано до неё.
        val eng = if (player.engineChosenByUser) player.enginePackage else rec.voiceEngine
        val voice = if (player.voiceChosenByUser) vce else rec.voice
        if (eng != player.enginePackage || voice != vce) {
            Diag.log(
                this, "tts",
                "голос книги оставляю прежний (движок ${eng ?: "системный"}, " +
                    "голос ${voice ?: "не назван"}): нынешний подставили мы"
            )
        }
        savePerBook(eng, voice, player.speed)
    }

    /** #55 (msg2669): панель голоса закрыта БЕЗ галочки и что-то меняли — текущие
     *  движок/голос/скорость плеера становятся глобальными (голос «для всех книг
     *  без своего голоса»). Зовётся при закрытии панели, а не в момент кликов:
     *  тогда настройка книги с галочкой не успевает заразить глобальные, в каком
     *  порядке ни выбирай. Если глобально движок не был выбран (null — системный),
     *  движок не «прилипает»: пишем только когда панель действительно что-то
     *  меняла (voicePanelDirty). */
    private fun persistGlobalProfile() {
        if (!player.isReady) return
        prefs.edit {
            val eng = player.enginePackage
            if (player.engineChosenByUser) {
                if (eng != null) putString(KEY_ENGINE, eng) else remove(KEY_ENGINE)
            } else {
                // 17.11.2026, журнал тестера 18:02 и 18:20: её движок молчал,
                // лестница отказов подставила `org.nobody.multitts`, человек закрыл
                // панель — и подменённый движок становился её выбором навсегда.
                // В настройках живёт только то, что выбрал человек.
                Diag.log(
                    this@MainActivity, "tts",
                    "не сохраняю движок ${eng ?: "системный"}: его подставила лестница " +
                        "отказов, а не человек"
                )
            }
            val list = player.voices
            val vc = voiceName?.takeIf { list.any { v -> v.name == it } }
            if (!player.voiceChosenByUser) {
                Diag.log(
                    this@MainActivity, "tts",
                    "не сохраняю голос ${vc ?: voiceName ?: "не назван"}: его подобрал " +
                        "движок, а не человек"
                )
            } else if (vc != null) {
                putString(KEY_VOICE, vc)
                // #70: вместе с глобальным голосом помним и его язык — иначе строка
                // «Язык» в Настройках осталась бы от прежнего голоса.
                // 29.10.2026 (жалоба по скриншоту: «язык русский, а голос
                // белорусский»): раньше язык не переписывался, если он не совпадал с
                // прежним выбором, и настройки хранили пару «ru + белорусский голос».
                // Выбранный голос КОНКРЕТНЕЕ языка-фильтра, поэтому его язык и
                // записываем — всегда.
                list.firstOrNull { it.name == vc }?.let { v ->
                    putString(KEY_VOICE_LANG, VoicePick.codeOf(v))
                }
            }
            // msg3550: по пустому списку настройку не стираем — «ещё не знаю» ≠
            // «голоса нет»; иначе закрытие панели в неудачный момент сносило
            // выбранный голос из настроек насовсем.
            // 17.11.2026: НЕ стираем KEY_VOICE и когда голос просто не нашёлся в
            // списке. Список движка приезжает с задержкой, и в её журнале
            // (18:11, 18:15) закрытие панели сносило выбранный голос, после чего
            // читалка говорила первым голосом подряд — даже суахили. Пропавший из
            // списка голос — это «подождем», а не «забудем».
            else if (voiceName != null) {
                Diag.log(
                    this@MainActivity, "tts",
                    "голос «$voiceName» сейчас не в списке движка (список мог " +
                        "опоздать) — настройку не трогаю"
                )
            }
            putFloat(KEY_SPEED, player.speed)
        }
    }

    /** Галочку «Запомнить для этой книги» сняли — свой голос забываем и
     *  возвращаемся к глобальным настройкам (включая системный движок, если
     *  глобально движок не выбран). [onDone] зовётся, когда движок переключён. */
    private fun clearBookVoice(onDone: (() -> Unit)? = null) {
        savePerBook(null, null, null)
        player.speed = prefs.getFloat(KEY_SPEED, 1f)
        refreshSpeedValue()
        val gEngine = prefs.getString(KEY_ENGINE, null)
        val gVoice = prefs.getString(KEY_VOICE, null)
        if (player.enginePackage != gEngine) {
            player.setEngine(gEngine) { ok ->
                handler.post {
                    // Та же защита, что в restoreEngineAndVoice: окно могло
                    // закрыться, пока движок переключался.
                    val p = livePlayer ?: return@post
                    if (ok && gVoice != null) {
                        p.selectVoice(gVoice)
                        voiceName = gVoice
                    }
                    // 07.10.2026: пара «движок + голос» сменилась — всё, что
                    // записано прежней (паузная фраза, кэш сыгранных, заготовки),
                    // больше не годится, и в паузе это тоже надо выбросить.
                    if (ok) ReaderEngine.restartAfterSwitch()
                    onDone?.invoke()
                }
            }
        } else {
            if (gVoice != null && gVoice != voiceName) {
                player.selectVoice(gVoice)
                voiceName = gVoice
                ReaderEngine.restartAfterSwitch()
            }
            onDone?.invoke()
        }
    }

    // ---------------- #105/#106: выделение фрагмента ----------------

    /** Подсветить начало выделения. Список — вся книга одной лентой (msg4308),
     *  поэтому начало фрагмента может быть в любой главе, а не только в текущей. */
    private fun refreshSelectionMarkers() {
        val a = selAnchor
        adapter.setSelectionAnchor(a?.chapter, a?.sentence)
    }

    /** Долгое нажатие на предложении: первое удержание отмечает начало
     *  фрагмента, второе (в любом месте книги) — открывает окно действий. */
    private fun onSentenceLongPressed(chapter: Int, sentence: Int) {
        val bk = book ?: return
        val cur = bk.chapters.getOrNull(chapter)?.sentences ?: return
        if (cur.isEmpty()) return
        if (playing) pausePlayback(keepFocus = true)
        val here = Place(chapter, sentence.coerceIn(0, cur.lastIndex))
        val a = selAnchor
        if (a == null) {
            selAnchor = here
            adapter.setSelectionAnchor(here.chapter, here.sentence)
            binding.sentenceList.showStatus(getString(R.string.sel_anchor_start))
        } else {
            showSelectionWindow(a, here)
        }
    }

    private fun placeGlobal(p: Place): Int =
        (chapterStart.getOrNull(p.chapter) ?: 0) + p.sentence

    private fun finishSelection() {
        selAnchor = null
        adapter.clearSelection()
    }

    private fun buildSelectionText(start: Place, end: Place): String {
        val bk = book ?: return ""
        val sb = StringBuilder()
        for (ch in start.chapter..end.chapter) {
            val cur = bk.chapters.getOrNull(ch)?.sentences ?: continue
            if (cur.isEmpty()) continue
            val from = if (ch == start.chapter) start.sentence.coerceIn(0, cur.lastIndex) else 0
            val to = if (ch == end.chapter) end.sentence.coerceIn(0, cur.lastIndex) else cur.lastIndex
            for (s in from..to) {
                val t = cur[s].text.replace(Regex("\\s+"), " ").trim()
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(t)
                }
            }
        }
        return sb.toString()
    }

    private fun selectionCount(start: Place, end: Place): Int {
        val bk = book ?: return 0
        var n = 0
        for (ch in start.chapter..end.chapter) {
            val cur = bk.chapters.getOrNull(ch)?.sentences ?: continue
            if (cur.isEmpty()) continue
            val from = if (ch == start.chapter) start.sentence else 0
            val to = if (ch == end.chapter) end.sentence else cur.lastIndex
            n += (to - from + 1).coerceIn(0, cur.size)
        }
        return n
    }

    private fun showSelectionWindow(a: Place, b: Place) {
        val start: Place
        val end: Place
        if (placeGlobal(a) <= placeGlobal(b)) {
            start = a
            end = b
        } else {
            start = b
            end = a
        }
        val count = selectionCount(start, end)
        val text = buildSelectionText(start, end)
        if (count == 0 || text.isBlank()) {
            finishSelection()
            binding.sentenceList.showStatus(getString(R.string.sel_empty))
            return
        }
        // Подсветить весь диапазон — теперь он виден целиком, даже если кусок
        // пересекает границу глав (в ленте они идут подряд, msg4308).
        adapter.setSelectionRange(
            start.chapter to start.sentence,
            end.chapter to end.sentence,
        )
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.sel_title, count))
            .setItems(arrayOf(
                getString(R.string.sel_read),
                getString(R.string.sel_copy),
                getString(R.string.sel_share),
                getString(R.string.sel_quote),
                getString(R.string.sel_cancel),
            )) { _, which ->
                when (which) {
                    0 -> startRangeRead(start, end)
                    1 -> copySelection(text)
                    2 -> shareSelection(text)
                    3 -> addSelectionToQuotes(start, text)
                    else -> {}
                }
            }
            .setNegativeButton(R.string.dialog_close, null)
            .create()
        dlg.setOnDismissListener { finishSelection() }
        dlg.show()
    }

    /** #106: «Прочитать выделенное» — читаем ровно отмеченный кусок и на его
     *  конце останавливаемся (дальше книгу не продолжаем). */
    private fun startRangeRead(start: Place, end: Place) {
        if (book == null) return
        if (playing) pausePlayback(keepFocus = true)
        goTo(start.chapter, start.sentence) // goTo сбрасывает старый rangeEnd
        rangeEnd = end
        requestStart()
    }

    private fun copySelection(text: String) {
        runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("bookvoice", text))
        }
        toast(getString(R.string.sel_copied))
    }

    private fun shareSelection(text: String) {
        val bk = book
        val bookName = listOfNotNull(
            docDisplayTitle(),
            bk?.author?.takeIf { it.isNotBlank() },
        ).joinToString(" — ")
        val sb = StringBuilder("“").append(text).append("”")
        if (bookName.isNotBlank()) sb.append("\n\n").append(bookName)
        shareText(sb.toString())
    }

    private fun addSelectionToQuotes(start: Place, text: String) {
        val bk = book ?: return
        val u = currentUri ?: return
        QuoteStore.upsert(this, Quote(
            id = UUID.randomUUID().toString(),
            uri = u,
            bookTitle = docDisplayTitle() ?: getString(R.string.app_name),
            author = bk.author?.takeIf { it.isNotBlank() },
            chapter = start.chapter,
            sentence = start.sentence,
            text = text.trim(),
            addedAt = System.currentTimeMillis(),
        ))
        toast(getString(R.string.sel_quote_saved))
        Vibra.confirm(this)
    }

    /** Общий шеринг текста (закладка #103, выделение #105). */
    private fun shareText(body: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.sel_share)))
        } catch (_: Exception) {
            toast("Поделиться не получилось")
        }
    }

    /** Текст предложения (ch, s), нормализованный (без лишних пробелов). */
    private fun sentenceTextAt(ch: Int, s: Int): String {
        val bk = book ?: return ""
        val cur = bk.chapters.getOrNull(ch)?.sentences ?: return ""
        val t = cur.getOrNull(s)?.text ?: return ""
        return t.replace(wsRun, " ").trim()
    }

    /**
     * «Считать такие строки репликами» (30.09.2026, просьба Сержа): знаки диктор
     * не читает, а вслепую их не угадать — берём ведущие знаки показанной строки и
     * кладём в свои знаки реплики. Если строка и так реплика (длинное тире или
     * «номер с тире»), говорим об этом, а не плодим лишние знаки.
     */
    private fun makeReplyFromSentence(ch: Int, s: Int) {
        val text = sentenceTextAt(ch, s)
        val bookName = currentName
        // 30.09.2026: как и у «убрать такие строки» — пишем, с чем пришли и почему
        // отказали: пустое имя книги молча ломало и это действие.
        Diag.log(
            this, "roles",
            "считать такие строки репликами: глава ${ch + 1}, предл. $s, " +
                "книга «${bookName ?: "?"}», строка «$text»",
        )
        if (text.isEmpty()) {
            toast(getString(R.string.dict_need_find))
            return
        }
        if (Roles.looksReplica(text)) {
            toast(
                getString(
                    if (Roles.numberDash(text)) R.string.reply_from_sentence_number
                    else R.string.reply_from_sentence_dash
                )
            )
            return
        }
        val mark = Roles.leadingMark(text)
        if (mark.isEmpty()) {
            toast(getString(R.string.reply_from_sentence_none))
            return
        }
        val book = bookName
        if (book.isNullOrBlank()) {
            Diag.log(this, "roles", "знак реплики из книги: имя книги пустое — знак некуда")
            toast(getString(R.string.reply_from_sentence_nobook))
            return
        }
        val cur = ReplyMarks.of(this, book)
        if (cur.list.any { it.equals(mark, ignoreCase = true) }) {
            toast(getString(R.string.reply_from_sentence_has))
            return
        }
        val m = ReplyMarks.addMark(this, book, mark)
        Diag.log(
            this, "roles",
            "знак реплики из книги: «$mark» (${Roles.markName(mark)}), книга «$book», " +
                "набор: ${m.list.joinToString(" ")}",
        )
        toast(
            getString(
                R.string.reply_from_sentence_added,
                m.list.joinToString(", ") { Roles.markName(it) },
            )
        )
    }

    // ---------- Умные замены: «убрать такие строки» (28.09.2026) ----------

    /**
     * «Убрать такие строки» из меню действий диктора: владелец показывает мусорную
     * строку, а приложение ищет по книге похожие и собирает правило, которое их
     * убирает ([DictSmart]).
     *
     * Ищем в фоне (проход по всей книге), затем спрашиваем: показываем число и
     * примеры — вслепую соглашаться нельзя. Правило сохраняется КНИЖНЫМ: оно
     * сработает только в этой книге и уйдёт вместе с ней.
     */
    private fun dropSimilarLines(ch: Int, s: Int) {
        val bk = book
        val sample = sentenceTextAt(ch, s)
        val bookName = currentName
        // 30.09.2026: пишем ВСЁ, с чем пришли, одной строкой. Прежняя запись
        // молчала в четырёх случаях из шести (книга не открыта, предложение не
        // нашлось, имя книги пустое, окно закрыли), и разбор жалобы «нажал — не
        // убралось» упирался в пустой журнал: у Сержа в files/dictionary_books.txt
        // не оказалось ни одного правила, а в журнале — ни одной строки про это.
        Diag.log(
            this, "dict",
            "убрать такие строки: глава ${ch + 1}, предл. $s, книга «${bookName ?: "?"}», " +
                "строка «$sample»",
        )
        if (bk == null) {
            Diag.log(this, "dict", "убрать такие строки: книга не открыта — нечего искать")
            return
        }
        if (sample.isEmpty()) {
            Diag.log(this, "dict", "убрать такие строки: предложение не нашлось")
            toast(getString(R.string.dict_need_find))
            return
        }
        if (bookName.isNullOrBlank()) {
            Diag.log(this, "dict", "убрать такие строки: имя книги пустое — правило некуда")
            toast(getString(R.string.dict_drop_nobook))
            return
        }
        toast(getString(R.string.dict_drop_searching))
        Thread {
            val found = DictSmart.find(bk, bookName, sample)
            handler.post {
                if (isFinishing || isDestroyed) {
                    Diag.log(this, "dict", "убрать такие строки: окно закрылось — ответ не показываю")
                    return@post
                }
                if (found == null) {
                    Diag.log(this, "dict", "умная замена: похожих строк не нашлось для «$sample»")
                    toast(getString(R.string.dict_drop_none))
                    return@post
                }
                Diag.log(
                    this, "dict",
                    "умная замена: нашлось строк ${found.count} (образец «${found.rule.find}»), " +
                        "показываю окно",
                )
                askDrop(found, bookName)
            }
        }.start()
    }

    /** Окно подтверждения: сколько строк уберём и как они выглядят. */
    private fun askDrop(found: DictSmart.Found, bookName: String) {
        val examples = found.examples.joinToString("; ")
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dict_drop_title))
            .setMessage(getString(R.string.dict_drop_ask, found.count, examples))
            .setPositiveButton(R.string.dict_drop_go) { _, _ ->
                Dict.addBookRule(this, found.rule)
                Diag.log(
                    this, "dict",
                    "умная замена: правило для книги «$bookName» на ${found.count} строк: ${found.rule.find}"
                )
                toast(getString(R.string.dict_drop_done, found.count))
            }
            .setNeutralButton(R.string.dict_drop_more) { _, _ ->
                Diag.log(this, "dict", "умная замена: показываю найденные строки списком")
                showDropExamples(found)
            }
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                Diag.log(this, "dict", "умная замена: владелец отказался — правило не сохраняю")
            }
            .show()
    }

    /** Показать найденные строки списком — прослушать перед согласием. */
    private fun showDropExamples(found: DictSmart.Found) {
        val items = found.examples.mapIndexed { i, t -> "${i + 1}. $t" }.toTypedArray()
        // Диалог создаём сами (а не цепочкой .show()): подписи строк ставятся
        // после показа (09.10.2026).
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dict_drop_examples, found.count))
            .setItems(items, null)
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
    }

    /** «Вернуть такие строки» (30.09.2026, вопрос Сержа «а если захочется вернуть
     *  назад?»): владелец встаёт на убранную строку и снимает правило, которое её
     *  убирает. Правило НЕ удаляем, а выключаем: строка снова читается, а само
     *  правило остаётся в словаре («Правила из книг») и его можно вернуть к работе.
     *  Текст книги при этом цел — правило трогает только озвучку, терять нечего. */
    private fun undropSimilarLines(ch: Int, s: Int) {
        val text = sentenceTextAt(ch, s)
        val bookName = currentName
        Diag.log(
            this, "dict",
            "вернуть такие строки: глава ${ch + 1}, предл. $s, книга «${bookName ?: "?"}», " +
                "строка «$text»",
        )
        if (text.isEmpty()) {
            toast(getString(R.string.dict_need_find))
            return
        }
        if (bookName.isNullOrBlank()) {
            Diag.log(this, "dict", "вернуть такие строки: имя книги пустое — правило не найти")
            toast(getString(R.string.dict_undrop_none))
            return
        }
        val rules = Dict.bookRulesRemoving(this, bookName, text)
        if (rules.isEmpty()) {
            Diag.log(this, "dict", "вернуть такие строки: правило не нашлось")
            toast(getString(R.string.dict_undrop_none))
            return
        }
        val shown = rules.joinToString("; ") { DictSmart.humanLine(it.find) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dict_undrop_title))
            .setMessage(getString(R.string.dict_undrop_ask, shown))
            .setPositiveButton(R.string.dict_undrop_go) { _, _ ->
                val n = Dict.disableBookRules(this, rules)
                Diag.log(
                    this, "dict",
                    "вернуть такие строки: выключил правил $n для книги «$bookName» — «$shown»",
                )
                toast(qtyPlural(R.plurals.dict_undrop_done, n))
            }
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                Diag.log(this, "dict", "вернуть такие строки: владелец отказался")
            }
            .show()
    }

    /** Есть ли у этой строки правило, которое её убирает: по этому признаку
     *  [ParagraphView] показывает или прячет пункт «Вернуть такие строки».
     *  Спрашивается по каждому предложению, которое диктор показывает на экране,
     *  поэтому здесь только книжные правила (их единицы) и ничего больше. */
    private fun canUndropLine(ch: Int, s: Int): Boolean {
        val text = sentenceTextAt(ch, s)
        if (text.isEmpty()) return false
        return Dict.bookRulesRemoving(this, currentName, text).isNotEmpty()
    }

    /** «Добавить в словарь» из меню действий диктора (27.09.2026): открываем
     *  правило словаря, отдав ему текст предложения, — из него приложение
     *  предложит слова флажками, чтобы слово не диктовать заново. */
    private fun openDictForSentence(ch: Int, s: Int) {
        val text = sentenceTextAt(ch, s)
        if (text.isEmpty()) {
            toast(getString(R.string.dict_need_find))
            return
        }
        Diag.log(this, "dict", "добавить в словарь из книги: глава ${ch + 1}, предл. $s")
        startActivity(
            Intent(this, DictRuleActivity::class.java)
                .putExtra(DictRuleActivity.EXTRA_SENTENCE, text)
        )
    }

    // ---------- Диалог «Голос чтения»: ползунки + движок → голоса (#1099/#1102/#1141) ----------

    /** Ползунок скорости/тона в диалогах ридера — те же значения (список [values]
     *  из RateSteps: у скорости 0.5..10.0, у тона 0.5..2.0) и та же озвучка
     *  (stateDescription с SDK 30), что у ползунков Настройки → «Голос»
     *  (SettingsActivity.addRateSlider). Встраивается в переданный контейнер;
     *  [apply] сам решает, куда писать значение (плеер/настройки/запись книги) —
     *  для скорости вызывающий учитывает галочку «Запомнить для книги» (#102). */
    private fun addRateSliderTo(
        container: LinearLayout,
        labelRes: Int,
        cd: String,
        start: Float,
        values: List<Float>,
        stepOf: ((Float) -> Int)? = null,
        apply: (Float) -> Unit,
    ) {
        // msg3929: значения приходят списком (RateSteps) — у скорости он длиннее
        // (0.5–10.0 с 05.10.2026), у тона прежний (до 2.0).
        val ticks = values.lastIndex
        fun valueOf(p: Int): Float = values[p.coerceIn(0, ticks)]
        fun progressOf(v: Float): Int = RateSteps.indexOf(values, v)
        fun rateLabel(v: Float): String = RateSteps.label(v)

        val startP = progressOf(start)
        val startV = valueOf(startP)
        val label = TextView(this).apply {
            text = getString(labelRes, rateLabel(startV))
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(0, 0, 0, dp2px(2f))
            // 29.10.2026, просьба Сержа: ползунок — ОДНА остановка диктора, а не
            // две. Подпись остаётся для глаз, но из обхода скринридера уходит, а
            // её текст назван в contentDescription ползунка: свайп сразу говорит
            // «Скорость, ползунок, 1.4». Прежде человек слышал «Скорость» и
            // только следующим свайпом попадал на сам ползунок.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        container.addView(label)

        val seek = RateSeekBar(this).apply {
            max = ticks
            progress = startP
            contentDescription = cd
            // 06.10.2026: свайп скринридером — свой шаг на каждом участке шкалы
            // (у скорости 0.1 внизу, 0.2 в середине, 0.5 наверху) вместо пятой
            // части диапазона, как даёт платформа. Ползунок без [stepOf] (тон)
            // идёт по одной ступени списка — 0.1, как и раньше.
            if (stepOf == null) a11yStep = 1 else a11yStepOf = { p -> stepOf(valueOf(p)) }
        }
        fun announce(v: Float) {
            val txt = rateLabel(v)
            if (Build.VERSION.SDK_INT >= 30) seek.stateDescription = txt
            else seek.contentDescription = "$cd, $txt"
        }
        announce(startV)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = valueOf(progress)
                apply(v)
                announce(v)
                label.text = getString(labelRes, rateLabel(v))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        container.addView(seek, sliderLp())
    }

    /** Отступ ползунка в панели — как bottomMargin у ползунков настроек. */
    private fun sliderLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp2px(6f) }

    /** Ползунок громкости чтения (0..100%) в диалогах ридера. Хранится Float 0..1
     *  в общем KEY_VOLUME — единый с Настройками → «Голос» (SettingsActivity.addVolumeSlider). */
    private fun addVolumeSliderTo(
        container: LinearLayout,
        key: String = KEY_VOLUME,
        labelRes: Int = R.string.volume_value,
        apply: (Float) -> Unit,
    ) {
        val startP = Math.round(prefs.getFloat(key, 1f) * 100).coerceIn(0, 200)
        val label = TextView(this).apply {
            text = getString(labelRes, startP)
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(0, 0, 0, dp2px(2f))
            // Ползунок — одна остановка диктора (см. addRateSliderTo).
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        container.addView(label)

        val cd = getString(R.string.volume_cd)
        val seek = RateSeekBar(this).apply {
            max = 200
            progress = startP
            contentDescription = cd
            // Громкость меряем процентами: свайп — пять процентов, а не десять,
            // как даёт платформа (см. [RateSeekBar]).
            a11yStep = 5
        }
        fun announce(p: Int) {
            val txt = "$p%"
            if (Build.VERSION.SDK_INT >= 30) seek.stateDescription = txt
            else seek.contentDescription = "$cd, $txt"
        }
        announce(startP)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = progress / 100f
                apply(v)
                announce(progress)
                label.text = getString(labelRes, progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        container.addView(seek, sliderLp())
    }

    // Включена ли в открытой шторке галочка «Запомнить для этой книги» — нужна
    // при закрытии шторки, чтобы зафиксировать профиль книги.
    private var voiceRememberChecked = false

    // #55 (msg2669): в этой сессии панели голоса что-то меняли (движок/голос/
    // скорость)? Закрыли без галочки и без изменений — глобальные настройки не
    // перезаписываем, чтобы простое «открыл-закрыл» не прибивало системный движок.
    private var voicePanelDirty = false

    /** Набор «Голос чтения» открытой панели: общий код с Настройками
     *  (VoicePicker.kt). Живёт, пока панель открыта. */
    private var voicePicker: VoicePicker? = null

    /** Хост набора для читалки (msg5618): набор спрашивает состояние и сообщает
     *  о выборе, а куда и когда писать — решает читалка: движок и голос слышны
     *  сразу, а в настройки они уходят при закрытии панели (#55, msg2669), когда
     *  уже известно, стоит ли галочка «Запомнить для этой книги». */
    private val pickerHost = object : VoicePicker.Host {
        override fun withPlayer(titleRes: Int, onReady: (SpeechPlayer, Boolean) -> Unit) {
            // У читалки плеер всегда под рукой — ждать и гасить нечего.
            onReady(player, false)
        }

        override fun playerOrNull(): SpeechPlayer? = player

        override fun hasBook(): Boolean = book != null

        override fun isPlaying(): Boolean = playing

        override fun togglePlay() = this@MainActivity.togglePlay()

        override fun currentVoice(): String? = voiceName

        /** Движок, выбранный в наборе прямо сейчас (см. VoicePicker.Host). */
        override fun currentEngine(): String? = player.enginePackage

        override fun rememberChecked(): Boolean = currentBookRecord()?.let {
            it.voiceEngine != null || it.voice != null || it.voiceSpeed != null
        } == true

        override fun rememberChanged(checked: Boolean) {
            voiceRememberChecked = checked
            if (checked) {
                persistPerBookProfile()
                toast(getString(R.string.voice_book_saved))
            } else {
                // Сняли галочку: свой голос книги забываем, движок вернётся на
                // глобальный — после переключения обновляем список голосов.
                clearBookVoice {
                    voicePicker?.resetLang()
                    voicePicker?.refresh()
                    toast(getString(R.string.voice_book_cleared))
                }
            }
        }

        override fun engineApplied(pkg: String) {
            // #55 (msg2669): движок в глобальные настройки в момент клика НЕ
            // пишем — иначе выбор «до галочки» заражал все книги без своего
            // голоса (msg2671). Куда писать решает hideVoicePanel при закрытии:
            // галочка → запись книги, без галочки → глобальные.
            // Перечитку текущего предложения набор делает сам, уже после того,
            // как движок действительно сменился (msg5604).
            voicePanelDirty = true
        }

        override fun voiceApplied(v: Voice, lang: String?) {
            voiceName = v.name
            voicePanelDirty = true
            // 29.11.2026 (просьба Сержа: «когда выбираю голос, он читает текущее
            // предложение, пускай читает образец»). Перечитку текущей фразы книги
            // ОТСЮДА убрали совсем: раньше здесь стоял restartAfterSwitch, и
            // вместо образца звучало предложение книги — то в виде «пробы», то с
            // продолжением чтения (история этой строки: msg5604, 29.10.2026).
            // Теперь на любой выбор голоса VoicePicker сам говорит образец
            // (VoicePicker.playSample, отдельным плеером) и ставит книгу на паузу,
            // а место в книге не двигается. Здесь остаётся только состояние.
        }

        override fun langApplied(code: String) {
            // Язык в панели читалки — только фильтр списка голосов: в настройки
            // он уйдёт при закрытии панели вместе с выбранным голосом (#70).
        }

        override fun openReplyWindow() {
            // Окно одно на оба входа: из книги оно открывается поверх читалки, и
            // «назад» из него возвращает в книгу (окно просто закрывается).
            startActivity(Intent(this@MainActivity, ReplyVoiceActivity::class.java))
        }

        /** Галочка «Чтение по ролям» в панели «Голос» (29.09.2026).
         *
         *  Роли переключаются НА ХОДУ: отдаём живому плееру новые настройки и
         *  перечитываем текущее предложение — иначе разницу было бы слышно
         *  только со следующей фразы, а с выключенными ролями ещё и не сразу
         *  понятно, сработало ли. */
        override fun replyToggled(on: Boolean) {
            Diag.log(
                this@MainActivity, "tts",
                "роли: ${if (on) "включены" else "выключены"} галочкой в панели голоса"
            )
            ReaderEngine.player?.setReplyVoice(
                on,
                prefs.getString(MainActivity.KEY_REPLY_ENGINE, null),
                prefs.getString(MainActivity.KEY_REPLY_VOICE, null),
            )
            if (book != null) ReaderEngine.restartAfterSwitch()
        }

        override fun redraw() = Unit

        override fun toast(msg: String) = this@MainActivity.toast(msg)

        // ——— Ручной способ чтения (29.10.2026) ———

        /** Пара «движок + голос» этой минуты: у книги голос может быть свой. */
        override fun readWay(): Int = ReadWay.of(this@MainActivity, wayEngine(), voiceName)

        override fun readWayChanged(way: Int) {
            ReadWay.set(this@MainActivity, wayEngine(), voiceName, way)
            // Применяем к живому плееру СРАЗУ: человек ждёт, что следующий звук
            // будет уже выбранным способом. Смена пути на середине фразы — это
            // обрыв звука, поэтому перечитываем текущее предложение заново
            // (так же поступает смена голоса, см. voiceApplied).
            player.applyForceMode()
            if (ReaderEngine.playing) ReaderEngine.restartAfterSwitch()
            toast("Способ чтения: ${ReadWay.label(way)}")
            voicePicker?.refresh()
        }

        override fun pauseKeepChanged(ms: Int) {
            player.pauseKeepMs = ms
            Diag.log(this@MainActivity, "tts", "пауза между предложениями: $ms мс (из панели голоса)")
        }
    }

    /** Движок, к которому относится ручной способ чтения ([ReadWay]): живой плеер
     *  знает его точно, настройки — до первого запуска движка. */
    private fun wayEngine(): String? = player.enginePackage ?: prefs.getString(KEY_ENGINE, null)

    // msg2679: «Читать» нажали, пока книга ещё открывалась (тяжёлый PDF
    // разбирается в фоне секунды) — намерение не теряем: стартуем сами по
    // готовности книги (см. openBook).
    private var playWantedWhileLoading = false    // msg2679: книга в процессе открытия (фоновый разбор). В это время кнопку
    // «Читать» НЕ отключаем (refreshChrome), чтобы нажатие регистрировалось и
    // вело к очереди старта, а не глоталось молча disabled-кнопкой.
    private var bookLoading = false
    // msg2849: загрузка реально была долгой — блок «подождите» (msg2685) успел
    // сработать через 2с. По этому флагу при готовности книги играет звуковой
    // сигнал: вибрацию в конце долгого ожидания можно перепутать с вибрацией
    // «ещё грузится», а короткий мелодичный «готово» не спутаешь.
    private var longLoadFired = false

    // #54 (msg2643): полноэкранный режим панели голоса. На время панели прячем
    // остальную читалку (всех соседей voiceArea в корне + список предложений),
    // чтобы панель со скроллом заняла весь экран; при закрытии всё возвращаем.
    private var voiceFullscreen = false
    private val voiceSavedViews = ArrayList<Pair<View, Int>>()

    /** «Голос чтения» (кнопка в нижнем ряду и пункт меню «⋮»): #54 (msg2643)
     *  открывает панель voicePanel НА ВЕСЬ ЭКРАН — читалка временно прячется
     *  (enterVoiceFullscreen). Содержимое — набор VoicePicker (msg5618): первая
     *  строка «Читать/Пауза» (msg5632 — образцов голоса нет, кнопка запускает
     *  чтение книги), строки движок/язык/голос, ползунки скорости/тона/громкости
     *  и галочка «Запомнить для этой книги» (#102). Тот же код, что в Настройках. */
    private fun toggleVoicePanel() {
        if (binding.voicePanel.isVisible) {
            hideVoicePanel()
            return
        }
        if (!player.isReady) {
            toast("Движок синтеза речи ещё не готов, попробуйте через секунду")
            return
        }
        // Шторка и поиск одновременно не нужны — закрываем панель поиска.
        if (searchPanelOpen()) closeSearchPanel()
        // Перестраиваем шторку из текущих значений при каждом открытии.
        val body = binding.voiceBody
        body.removeAllViews()
        voicePanelDirty = false
        body.setPadding(dp2px(4f), dp2px(8f), dp2px(4f), dp2px(8f))

        // #75 (msg5610/5614/5618): движок / язык / голос / «Читать» и галочка
        // «Запомнить для этой книги» — ТОТ ЖЕ код, что в Настройках
        // (VoicePicker.kt). Раньше это были две разные поделки: тут строки
        // объявлялись «кнопкой», в Настройках — обычным текстом, и «Прослушать»
        // в двух местах значило разное. Теперь порядок, подписи и элементы
        // совпадают буквально; отличается только КОГДА выбор уходит в настройки
        // (тут — при закрытии панели, #55/msg2669; в Настройках — сразу).
        val picker = VoicePicker(this, prefs, pickerHost)
        voicePicker = picker
        picker.build(body)
        // Галочка могла стоять ещё до открытия панели (у книги уже есть свой
        // голос) — тогда закрытие панели обязано писать в книгу, а не в общие
        // настройки. Ставим зеркало ДО addRemember: сама галочка уже в этом
        // состоянии, и её слушатель сработал бы зря.
        voiceRememberChecked = pickerHost.rememberChecked()

        // Ползунки — как Настройки → «Голос»: скорость, тон, громкость.
        // Скорость: применяем к плееру сразу (новую слышно на лету), но в
        // глобальные НЕ пишем до закрытия панели — #55 (msg2669): выбор «до галочки»
        // не должен заражать общие настройки. Куда писать решает hideVoicePanel
        // (галочка → запись книги, без → глобальные). В отличие от тон/громкость,
        // которые всегда общие, скорость может быть своя у книги (#102).
        addRateSliderTo(
            body, R.string.speed_value, "Скорость", currentSpeed(), RateSteps.SPEED,
            stepOf = RateSteps::speedSwipeStep,
        ) { v ->
            voicePanelDirty = true
            if (player.isReady) player.speed = v
            refreshSpeedValue()
            updateStats()
        }
        addRateSliderTo(body, R.string.tone_value, "Тон", prefs.getFloat(KEY_PITCH, 1f), RateSteps.PITCH) { v ->
            prefs.edit { putFloat(KEY_PITCH, v) }
            if (player.isReady) player.pitch = v
        }
        addVolumeSliderTo(body) { v ->
            prefs.edit { putFloat(KEY_VOLUME, v) }
            if (player.isReady) player.volume = v
        }

        // 29.10.2026 (просьба Сержа): переключатели «как читать» — ПОСЛЕ ползунков,
        // а не сразу под голосом. Порядок панели: движок, язык, голос, скорость,
        // тон, громкость, «Как читать», пауза, «По ролям», словарь, «Запомнить».
        body.addView(picker.wayBlock())

        // «По ролям» с галочкой рядом — внизу набора (просьба Сержа 29.09.2026).
        body.addView(picker.replyBlock())

        // Словарь произношения — той же строкой, что в Настройках → «Голос»
        // (VoicePicker.dictRow): параметры голоса в обоих входах одинаковые.
        body.addView(picker.dictRow())

        // Галочка «Запомнить для этой книги» с подсказкой — тоже из набора.
        picker.addRemember(body)


        // #54 (msg2643): панель голоса «на весь экран» — прячем остальную
        // читалку, а не показываем шторку над списком. Скролл внутри занимает
        // весь экран, поэтому галочка «Запомнить для этой книги» (msg2639)
        // больше не обрезается невидимым краем шторки — до неё всегда можно
        // доскроллить.
        enterVoiceFullscreen()
        binding.voicePanel.visibility = View.VISIBLE
        binding.voicePanel.post {
            binding.tvVoiceTitle.showStatus(getString(R.string.voice_settings))
        }
    }

    /** Закрыть шторку голоса (кнопка «Свернуть», повторное нажатие «Голос»).
     *  При включённой галочке «Запомнить для этой книги» фиксируем профиль книги
     *  (движок/голос/скорость) — как раньше при закрытии диалога: скорость мог
     *  изменить слайдер в шторке, поэтому обновляем подпись и статистику. */
    private fun hideVoicePanel() {
        if (binding.voicePanel.visibility != View.VISIBLE) return
        binding.voicePanel.visibility = View.GONE
        // Возвращаем читалку: соседи voiceArea и список предложений на место,
        // панели/скроллу — исходные параметры (следующее открытие заново
        // развернёт их через enterVoiceFullscreen).
        exitVoiceFullscreen()
        if (book != null && voiceRememberChecked) {
            persistPerBookProfile()
            refreshSpeedValue()
            updateStats()
        } else if (voicePanelDirty) {
            // #55 (msg2669): галочки нет (или книги нет) и что-то меняли — закрыли
            // панель, значит выбранные движок/голос/скорость становятся ГЛОБАЛЬНЫМИ
            // («для всех книг без своего голоса»). Запись здесь, а не в момент
            // клика, чинит порядок «выбрал голос, потом поставил галочку»: при
            // галочке белорусский выбор уже ушёл в книгу выше и глобальные не задел.
            persistGlobalProfile()
            refreshSpeedValue()
        }
        voiceRememberChecked = false
        voicePanelDirty = false
        // Панель закрыта — набору больше нечего перерисовывать (updatePlayButton
        // дёргает его подпись; без панели строк на экране нет).
        voicePicker = null
        // 29.10.2026, жалоба Сержа: «выбрал голос, вернулся в книгу — речь
        // кончилась, а кнопка стоит на „Пауза“». Кнопка показывает ЖИВОЕ состояние
        // движка ([ReaderEngine.playing]), но подпись обновляется только по
        // событию смены состояния; пока панель занимала весь экран, кнопка была
        // спрятана, и последнее событие могло пройти мимо глаза. Поэтому, выходя из
        // панели, ВСЕГДА сверяем подпись кнопки с движком, а не ждём события.
        updatePlayButton()
    }

    /** #54: развернуть панель голоса на весь экран. Прячем всех соседей voiceArea
     *  в корневом вертикальном ряду (шапку, иконки, позицию, слайдер, скорость,
     *  главы, статистику, нижний ряд) и список предложений; панели и её скроллу
     *  задаём вес 1, чтобы она заполнила экран и внутри реально скроллилась. */
    private fun enterVoiceFullscreen() {
        if (voiceFullscreen) return
        voiceFullscreen = true
        voiceSavedViews.clear()
        val root = binding.root as LinearLayout
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i)
            if (v !== binding.voiceArea) {
                voiceSavedViews.add(v to v.visibility)
                v.visibility = View.GONE
            }
        }
        // Список предложений живёт внутри voiceArea, поэтому его прячем отдельно
        // (и запоминаем — вернуть надо тем же значением).
        voiceSavedViews.add(binding.sentenceList to binding.sentenceList.visibility)
        binding.sentenceList.visibility = View.GONE
        voiceSavedViews.add(binding.hiddenArea to binding.hiddenArea.visibility)
        binding.hiddenArea.visibility = View.GONE
        binding.voicePanel.layoutParams =
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        binding.voiceScroll.layoutParams =
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
    }

    /** #54: свернуть полноэкранную панель — вернуть все спрятанные view и
     *  исходные layout-параметры панели/скролла. */
    private fun exitVoiceFullscreen() {
        if (!voiceFullscreen) return
        voiceFullscreen = false
        for ((v, vis) in voiceSavedViews) v.visibility = vis
        voiceSavedViews.clear()
        // Возвращаем картину по НАСТРОЙКАМ показа: пока шторка была открыта,
        // настройки могли поменять (ушли в «Реплики» или в Настройки), и простое
        // возвращение прежних значений показало бы устаревшее.
        applyReaderUi()
        binding.voicePanel.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        binding.voiceScroll.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun dp2px(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    /** Кнопка читалки: где хранится её действие, что стоит по умолчанию,
     *  как называется её место (для различения дублей) и какой ключ отвечает
     *  за её показ на экране. Порядок в READER_BUTTONS — как в разметке:
     *  верхний ряд (крупные шаги), потом нижний (пред./след.).
     *
     *  Класс объявлен здесь, а не внутри companion: из другого файла он
     *  виден как MainActivity.ReaderButton, а вложенный в companion — нет
     *  (пришлось бы писать MainActivity.Companion.ReaderButton). */
    internal class ReaderButton(
        val key: String,
        val def: String,
        val longKey: String,
        val longDef: String,
        val posRes: Int,
        val uiKey: String,
    )

    companion object {
        // Живой ридер, если он открыт — экран настроек через него меняет
        // скорость/голос сразу, а не «на следующий запуск».
        @Volatile
        internal var active: MainActivity? = null

        /** msg4673: пауза между проговариванием процента при драге по бегунку.
         *  Процент меняется быстро — без паузы быстрый проезд по книге забил бы
         *  очередь речи скринридера десятками чисел. 150 мс на слух — «на ходу»,
         *  но не поток. */
        private const val SCRUB_ANNOUNCE_MS = 150L

        /** 30.10.2026: пауза между числами при щипке по тексту. Шаг шрифта — 2 sp,
         *  и за один щипок их проходит до двадцати; без паузы диктор захлебнулся бы
         *  и отстал от пальцев. 250 мс — «быстренько», как просил тестер. */
        private const val FONT_ANNOUNCE_MS = 250L

        /** 12.11.2026: через сколько молчания поиск вслух скажет «ищу». Проход по
         *  книге быстрый (десятки миллисекунд, см. [SearchMatch]), и говорить
         *  «ищу» перед готовым результатом — лишний голос. Но на толстой книге
         *  пауза есть, и всё это время человек тыкает «Далее», ничего не слыша и
         *  решая, что кнопка сломалась. 300 мс — порог, после которого молчание
         *  уже похоже на поломку. */
        private const val SEARCH_SLOW_MS = 300L

        /** 30.10.2026: сколько держим короткую подпись ползунка («19%») после
         *  последнего изменения. Полторы секунды — чтобы серия свайпов по
         *  ползунку звучала одними числами, а не фразой «прочитано …» каждый
         *  раз, и чтобы по остановке подпись вернулась к полной. */
        private const val SLIDER_ADJUST_MS = 1500L

        /** msg4665: расширения, которые BookVoice прочитать не может, но которые
         *  книга может получить из сетевой библиотеки (mobi/rtf/html/doc, а
         *  также .rar — это PDF внутри архива RAR). msg4853: тот же список
         *  нужен и при открытии файла снаружи — там он говорит правду про
         *  формат вместо общего «не поддерживается» (LibraryActivity). */
        internal val UNREADABLE_EXTS = listOf("mobi", "rtf", "doc", "rar", "djvu")

        /** Короткий снимок живой читалки для строки о падении (пишет
         *  BookVoiceApp в diag.log): какая книга открыта, читает ли, скорость.
         *  Если ридер закрыт или поля ещё не готовы — сокращаемся. */
        internal fun liveSnapshot(): String {
            val a = active ?: return "ридер закрыт"
            return runCatching {
                val t = a.book?.title?.takeIf { it.isNotBlank() } ?: "без названия"
                val state = if (a.playing) "читает" else "на паузе"
                "книга «$t», глава ${a.chapterIdx + 1}, $state, скорость ${a.player.speed}"
            }.getOrDefault("книга открыта")
        }

        internal const val EXTRA_URI = "uri"

        /** 16.12.2026 (просьба Сержа): в конце книги предлагать следующую из той же
         *  серии. По умолчанию включено — иначе смысл групп на полке теряется;
         *  выключается одной галочкой в настройках. */
        internal const val KEY_NEXT_SERIES = "next_series_ask"
        internal const val EXTRA_CHAPTER = "chapter"
        internal const val EXTRA_SENTENCE = "sentence"
        /** Книга открыта из каталога (CatalogActivity): «назад» возвращает в каталог. */
        internal const val EXTRA_FROM_CATALOG = "from_catalog"
        /** msg1245: интент несёт КОНКРЕТНОЕ место (цитата из QuotesActivity) —
         *  открыть там, а не с сохранённого места записи. */
        internal const val EXTRA_EXPLICIT_PLACE = "explicit_place"

        internal const val KEY_URI = "uri"

        /** Имя последней открытой книги (29.09.2026). Нужно словарю: по нему
         *  предлагается «правило только для этой книги», а `ReaderEngine` имя
         *  книги между запусками не держит. */
        internal const val KEY_LAST_BOOK_NAME = "last_book_name"
        internal const val KEY_CHAPTER = "chapter"
        internal const val KEY_SENTENCE = "sentence"
        internal const val KEY_SPEED = "speed"
        internal const val KEY_PITCH = "pitch"
        internal const val KEY_VOLUME = "volume"
        internal const val KEY_VOICE = "voice"
        internal const val KEY_ENGINE = "engine"

        /** #70 (msg5511): выбранный ЯЗЫК голоса. Список голосов движка режется по
         *  языку, и помнить его надо между запусками: иначе после перезапуска
         *  голос выбран, а язык в строке «Язык» — пусто. Код ISO 639-2 («rus»). */
        internal const val KEY_VOICE_LANG = "voice_lang"

        /** Реплики другим голосом (26.09.2026). Ключи свои: у реплик отдельный
         *  голос и, если человек так захотел, отдельный движок. */
        internal const val KEY_REPLY_ON = "reply_on"
        internal const val KEY_REPLY_ENGINE = "reply_engine"
        internal const val KEY_REPLY_LANG = "reply_lang"
        internal const val KEY_REPLY_VOICE = "reply_voice"
        internal const val KEY_REPLY_SPEED = "reply_speed"
        internal const val KEY_REPLY_PITCH = "reply_pitch"
        internal const val KEY_REPLY_VOLUME = "reply_volume"

        /** msg5726: голос, выбранный КОНКРЕТНОМУ движку (префикс ключа, дальше
         *  пакет движка). Раньше голос был один на всё приложение: сменил движок
         *  — строка «Голос» показывала имя голоса прошлого движка, которого у
         *  нового нет (Сергей, msg5722: «движок переключил, а на кнопке голоса
         *  остался голос от прошлого движка»). Тот же выбор, кстати, затирался
         *  при выборе голоса у нового движка — вернуться к прежнему движку
         *  означало выбирать голос заново. Теперь у каждого движка своя запись,
         *  и возврат движка возвращает его голос. */
        internal const val KEY_VOICE_BY_ENGINE = "voice_by_engine"

        /** Ключ записи «голос этого движка». null-пакет — системный движок. */
        private fun voiceEngineKey(pkg: String?): String =
            "$KEY_VOICE_BY_ENGINE:${pkg ?: "system"}"

        /** Голос, который человек подобрал этому движку, или null. */
        internal fun voiceForEngine(prefs: SharedPreferences, pkg: String?): String? =
            prefs.getString(voiceEngineKey(pkg), null)

        /** Запомнить голос за движком. По пустому списку голосов не зовётся —
         *  там «ещё не знаю», а не «голос такой». */
        internal fun rememberVoiceForEngine(prefs: SharedPreferences, pkg: String?, voice: String) {
            prefs.edit { putString(voiceEngineKey(pkg), voice) }
        }
        /** msg6416: сколько ждём, пока заказанная нами строка встанет наверх
         *  ленты. Пока ждём — прокрутка считается нашей, и место книги с неё
         *  не берётся (иначе переход вперёд откатывался назад). Обычно строка
         *  встаёт за один кадр; срок — только страховка от залипания. */
        internal const val SELF_SCROLL_MS = 1500L

        internal const val KEY_AUTO = "auto"
        internal const val KEY_AUTO_START = "auto_start"
        // msg2685: о долгом открытии книги сообщаем всегда (30.09.2026 галочка
        // «Сообщать, если книга открывается долго» убрана вместе с ключом).
        // 30.09.2026: ключ KEY_AUTO_RESUME («продолжать после чужого плеера»)
        // тоже убран: возврат звука продолжает чтение всегда (ReaderEngine).
        // «Названия строк в тексте» (29.09.2026, просьба Сержа): называть ли
        // «Абзац» и «Разделитель» при обходе текста и при переходах. По умолчанию
        // включено. Выключенное — мы молчим: ни при свайпах по тексту, ни на
        // прыжках по абзацам и разделителям. Пометка «заголовок» у названий глав
        // этой настройке не подчиняется: её слово говорит сам диктор, и по ней же
        // он умеет ходить своим переходом по заголовкам.
        internal const val KEY_LINE_NAMES = "say_line_names"
        internal const val KEY_STEP = "step"
        internal const val STEP_SENTENCE = "sentence"
        internal const val STEP_PARAGRAPH = "paragraph"
        internal const val STEP_CHAPTER = "chapter"
        // «Кнопки глав шагают» (0.3.37): по чём ходит «Предыдущая/Следующая глава».
        // Default CH_NAV_ALL — как раньше. Режимы sent/paragraph (msg2531/2539) —
        // мелкий шаг: кнопки листают по предложениям/абзацам, как «Пред./След.»;
        // major/chapters/all — скачок по узлам разметки FB2 (см. chapterStopIndexes).
        // msg5295: настройки больше нет — уровень несёт само действие (G_*_CH/
        // MAJOR/HEADER, HS_CHAPTER/MAJOR/HEADER), ключ оставлен под перенос.
        internal const val KEY_CH_NAV = "ch_nav"
        internal const val CH_NAV_SENT = "sentence"
        internal const val CH_NAV_PARAGRAPH = "paragraph"
        internal const val CH_NAV_MAJOR = "major"
        internal const val CH_NAV_CHAPTERS = "chapters"
        internal const val CH_NAV_ALL = "all"

        // msg5220: у каждой из четырёх кнопок читалки своё действие из общей
        // палитры (GESTURE_ACTIONS). msg5266: действий у кнопки стало два —
        // короткое нажатие (KEY_BTN_*) и долгое (KEY_BTN_*_LONG); оба выбираются
        // в «Управлении», список по долгому нажатию убран. KEY_STEP/KEY_CH_NAV
        // остались только источником разового переноса: KEY_STEP — в действия
        // кнопок (migrateReaderButtons), KEY_CH_NAV — в шаг «глава» кнопок
        // гарнитуры (migrateHeadsetStep, msg5295). Боевых читателей у ключей нет.
        internal const val KEY_BTN_PREV_SENT = "btn_prev_sent"
        internal const val KEY_BTN_NEXT_SENT = "btn_next_sent"
        internal const val KEY_BTN_PREV_CH = "btn_prev_ch"
        internal const val KEY_BTN_NEXT_CH = "btn_next_ch"
        internal const val KEY_BTN_PREV_SENT_LONG = "btn_prev_sent_long"
        internal const val KEY_BTN_NEXT_SENT_LONG = "btn_next_sent_long"
        internal const val KEY_BTN_PREV_CH_LONG = "btn_prev_ch_long"
        internal const val KEY_BTN_NEXT_CH_LONG = "btn_next_ch_long"
        internal const val KEY_BTN_MIGRATED = "btn_actions_migrated"
        // msg5295: свой рубильник у переноса шага гарнитуры (см. migrateHeadsetStep).
        internal const val KEY_HS_MIGRATED = "hs_step_migrated"
        // Конструктор экрана (msg5220): четыре кнопки прячутся по одной; старые
        // парные ключи KEY_UI_SENT/KEY_UI_CHAPTERS — только для переноса.
        internal const val KEY_UI_PREV_SENT = "ui_prev_sent"
        internal const val KEY_UI_NEXT_SENT = "ui_next_sent"
        internal const val KEY_UI_PREV_CH = "ui_prev_ch"
        internal const val KEY_UI_NEXT_CH = "ui_next_ch"
        // 30.09.2026: строки прокрутки Серж сначала просил убрать совсем, но
        // потом уточнил: «нет, последнюю правку я не то хотел сказать» — настройки
        // вернулись на место в том виде, в каком были согласованы (см. «Чтение»).
        internal const val KEY_SCROLL = "scroll_to_current"
        // Портянка (msg4338): прокрутка рукой становится местом чтения. Выкл —
        // прежнее поведение: место двигают только чтение, кнопки и ползунок.
        internal const val KEY_SCROLL_PLACE = "scroll_moves_place"
        // Портянка (msg4372, вариант А): во время чтения отпущенная прокрутка
        // перекидывает голос на верхнюю строку — он читает дальше с неё.
        internal const val KEY_SCROLL_FOLLOW = "scroll_follows_reading"

        // 30.10.2026: строки «Где держать читаемое предложение» больше нет
        // (просьба тестера: «чтобы меньше было путаницы»). Читаемое при переходах
        // встаёт только наверх, а по ходу чтения страница переворачивается сама
        // (см. [showCurrent] и [sentenceFullyVisible]).

        /** 24.10.2026: срок ожидания сетевого голоса, мс (0 — по таблице, как было).
         *  Строка за дверью опытных настроек, как «Network timeout» у @Voice:
         *  медленная сеть иначе не подкрутить. Читает [SpeechPlayer.netTimeout]. */
        internal const val KEY_NET_TIMEOUT = "net_tts_timeout_ms"

        /** 24.10.2026: «сетевые голоса только по Wi-Fi» (как у @Voice). Пока не
         *  подключена к чтению — строку ставим вместе с лестницей отказов: без
         *  локального голоса на замену выключать сетевое чтение нечем. */
        internal const val KEY_NET_WIFI_ONLY = "net_tts_wifi_only"

        /** 24.10.2026: сколько раз повторять запрос к сетевому голосу, прежде чем
         *  признать отказ (у @Voice 1…10). */
        internal const val KEY_NET_RETRIES = "net_tts_retries"

        /** БЫВШИЙ ключ «Альтернативного способа чтения» (24.10.2026). Способ
         *  чтения поменялся местами: обычный — голосом движка, файловый стал
         *  обходным ([KEY_READ_FILES]). Этот ключ ОСТАВЛЕН только для миграции:
         *  его не удаляем, чтобы откат на прежнюю версию не сломал настройки, и
         *  больше нигде, кроме [PrefsMigration], не читаем. */
        internal const val KEY_ALT_VOICE = "alt_direct_voice"

        /** 24.10.2026: «Читать файлами (обходной способ)» — человек сам просит
         *  прежний файловый путь (движок пишет файл, играет наша читалка).
         *
         *  По умолчанию ВЫКЛЮЧЕН: обычное чтение — голосом движка, как у @Voice.
         *  Миграция прежнего ключа — [PrefsMigration.migrate] (смысл старой
         *  галочки не переворачиваем: снял её человек — значит хотел файлы). */
        internal const val KEY_READ_FILES = "read_files"

        /** msg5604: сколько тишины оставлять на стыке фраз, мс. Значение строки
         *  «Пауза между фразами»: движок дописывает по краям файла свою тишину
         *  (у сетевых голосов Google — 0,5–0,7 с на фразу), и раньше мы оставляли
         *  от неё жёстко 50 мс в голове и 83 мс в хвосте. 130 мс — ровно как
         *  было; 0 — срезать всё, что дописал движок. */
        internal const val KEY_PAUSE_KEEP = "pause_keep_ms"
        internal const val PAUSE_KEEP_DEFAULT = 130
        // msg4721: тихий поток на время чтения — не давать засыпать звуковому каналу
        // (Bluetooth-гарнитура не уходит в сон и не откусывает начало фразы).
        // Галочка живёт в «Чтении», раздел «Звук и стыки» (msg5067). 24.10.2026:
        // САМА больше не включается — только человеком (просьба Сержа: «пускай по
        // умолчанию будет выключена», см. KeepAwake.noteDirectNeedsSilence).
        internal const val KEY_SILENT_KEEPALIVE = "silent_keepalive"

        /** Уровень тихого потока: 1 — младший разряд (−90 дБ, ухо не слышит),
         *  дальше громче. Строка «Громкость тихого потока» в «Чтении».
         *  Зачем уровень: часть гарнитур считает тишиной даже такой поток, и
         *  человеку нужно поднять его самому — иначе галочка «стоит, а толку нет». */
        internal const val KEY_SILENT_LEVEL = "silent_level"
        internal const val SILENT_LEVEL_DEFAULT = 1
        internal const val KEY_TAP_TO_PLAY = "tap_to_play"
        internal const val KEY_TOC_PLAY = "toc_play"
        internal const val KEY_BM_PLAY = "bm_play"
        internal const val KEY_SEARCH_PLAY = "search_play"
        // 0.4.74: читать ли сразу после шага по книге (кнопки и свайпы «глава»,
        // «абзац», «предложение», «Прыжок»). Просьба Сергея: «на паузе должно
        // начинать читать».
        internal const val KEY_NAV_PLAY = "nav_play"
        internal const val KEY_START = "start"

        // Конструктор экрана чтения (#58): какие элементы читалки показывать.
        internal const val KEY_UI_SENT = "ui_sentence_arrows"
        internal const val KEY_UI_PLAY = "ui_play_pause"
        internal const val KEY_UI_CHAPTERS = "ui_chapter_arrows"
        internal const val KEY_UI_SLIDER = "ui_slider"
        internal const val KEY_UI_POSITION = "ui_position"
        internal const val KEY_UI_STATS = "ui_stats"
        // 11.12.2026 (просьба Сержа: «как аудиокнига»): показывать ли ленту
        // предложений. Снята — вместо текста одна строка о месте чтения
        // (binding.hiddenStatus), кнопки и ползунок остаются как были.
        internal const val KEY_UI_TEXT = "ui_book_text"
        internal const val KEY_UI_TOC = "ui_toc"
        internal const val KEY_UI_BOOKMARK = "ui_bookmark"
        internal const val KEY_UI_SPEED = "ui_speed_buttons"
        internal const val KEY_UI_SEARCH = "ui_search_button"
        // msg2766: кнопка «Голос» нижнего ряда читалки — скрывается конструктором.
        internal const val KEY_UI_VOICE = "ui_voice"

        // в конструктор ui_*: выключена — кнопки нет и история переходов не копится.

        // #99: останавливать чтение, когда отключаются наушники
        // (ACTION_AUDIO_BECOMING_NOISY). Default ВКЛ — так сейчас себя ведёт
        // большинство плееров, и это осознанное изменение.
        internal const val KEY_PAUSE_HEADSET = "pause_when_headphones_out"

        // #85 (msg5895/5899): останавливать чтение, когда зажигается экран —
        // и когда его разблокируют. Галочка, по умолчанию снята — у тех, кто
        // читает под погашенным экраном, поведение не должно меняться само.
        // Загорание от уведомления от нажатия кнопки питания не отличить
        // (msg5911/5915), но Сергей решил (22.09.2026): пусть будет так, вспышки
        // на уведомления он гасит в системе сам. Между этим настройка была
        // переключателем в три состояния (msg5919) и убиралась целиком (msg6022).
        // Ключ НЕ переиспользует старый `pause_when_screen` — там лежало число.
        internal const val KEY_PAUSE_ON_SCREEN = "pause_on_screen"

        /** 23.09.2026: пауза, когда телефон перевёрнут экраном вниз (и чтение
         *  продолжается, когда перевернули экраном вверх). Галочка в «Чтении»,
         *  по умолчанию снята. Ключ читает [FaceDownPause] сам. */
        internal const val KEY_PAUSE_FACE_DOWN = "pause_face_down"

        // msg5923/5931: прятать системные кнопки («назад/домой/недавние») в окне
        // книги. Три состояния, как у соседней строки: показывать (default) /
        // скрывать во время чтения / скрывать, пока открыта книга. Default —
        // «показывать»: скрытая панель возвращается только смахиванием от нижнего
        // края, и человек, который этого не знает, вышел бы из книги только через
        // «Выход» в шторке (см. ReaderBars).
        internal const val KEY_READER_BARS = "reader_bars"

        /** Панель на месте — по умолчанию. */
        internal const val BARS_SHOW = 0

        /** Панель уходит на время чтения и сама возвращается на паузе. */
        internal const val BARS_HIDE_READING = 1

        /** Панели нет всё время, пока открыта книга. */
        internal const val BARS_HIDE_BOOK = 2

        // #98: что делать после настоящего звонка — «Остановиться» (как сейчас)
        // или «Продолжить чтение»; при продолжении — откат на N предложений.
        internal const val KEY_AFTER_CALL = "after_call"
        internal const val AFTER_CALL_STOP = "stop"
        internal const val AFTER_CALL_CONTINUE = "continue"
        internal const val KEY_AFTER_CALL_REWIND = "after_call_rewind"
        internal const val AFTER_CALL_REWIND_NONE = "none"
        internal const val AFTER_CALL_REWIND_2 = "2"
        internal const val AFTER_CALL_REWIND_5 = "5"
        internal const val AFTER_CALL_REWIND_10 = "10"

        // msg2093: «Отступать назад при старте» — при первом старте чтения после
        // открытия книги начать на N предложений раньше места остановки (вспомнить,
        // что там было). NONE — выключено (по умолчанию). Работает и для авто-старта,
        // и для ручного «Читать»; один раз за открытие.
        internal const val KEY_START_REWIND = "start_rewind"
        internal const val START_REWIND_NONE = "none"
        internal const val START_REWIND_2 = "2"
        internal const val START_REWIND_5 = "5"

        internal const val START_LIBRARY = "library"
        internal const val START_LAST = "last"

        // Куда «Назад» выходит из открытой книги (#43).
        internal const val KEY_EXIT = "exit_reader"
        internal const val EXIT_DESKTOP = "desktop"
        internal const val EXIT_LIBRARY = "library"

        // msg3081+: панель быстрого доступа (пять кнопок-ячеек) в читалке.
        // KEY_QUICK_PANEL — видимость панели («показана/скрыта», живёт между
        // входами в читалку); KEY_QUICK_PIN_<i> — закреплённая книга за ячейкой i
        // (uri строкой; null/нет ключа — ячейка свободна, в ней недавняя).
        internal const val KEY_QUICK_PANEL = "quick_panel"
        internal const val KEY_QUICK_PIN = "quick_pin_"

        // msg2136: кнопки гарнитуры „назад/вперёд“ — у каждой своя настройка шага
        // („Выключено“ / предложение / абзац / глава). Значение pref — одна из
        // HS_* констант. По умолчанию — „Предложение“ (msg2152): тройное постукивание
        // листает книгу. „Выключено“ — кнопка ничего не делает: паузу/продолжение
        // Сергей держит на двойном постукивании (отдельная команда play/pause), а не
        // на next/prev, поэтому прежнее „next = пауза“ больше не нужно.
        internal const val KEY_HS_PREV = "headset_prev"
        internal const val KEY_HS_NEXT = "headset_next"
        internal const val HS_OFF = "off"
        internal const val HS_SENTENCE = "sentence"
        internal const val HS_PARAGRAPH = "paragraph"
        internal const val HS_CHAPTER = "chapter"
        // msg5295: уровень «главы» у кнопки гарнитуры — не отдельная настройка, а
        // три отдельных шага, как у свайпов и кнопок читалки (G_NEXT_CH/MAJOR/
        // HEADER): глава без вложенных подразделов / крупный раздел / любой
        // заголовок. Раньше уровень жил строкой «Шаг „главы“ на гарнитуре»
        // (ключ CH_NAV); разовый перенос — migrateHeadsetStep.
        internal const val HS_MAJOR = "major"
        internal const val HS_HEADER = "header"
        // msg5250: шаг гарнитуры «прыжок» — сразу N предложений в сторону кнопки
        // (сколько именно, берём из настроек прыжка: у «вперёд» своё число, у
        // «назад» своё). Направление задаёт сама кнопка, как у прочих шагов.
        internal const val HS_SENT_N = "sent_n"

        // msg5234: прыжок — шаг сразу на N предложений. Число задаётся человеком
        // (две строки в «Управлении»), поэтому в пункте палитры оно подставляется
        // в название, а на кнопке читалки стоит короткая подпись «+15»/«−15».
        internal const val KEY_JUMP_FWD = "jump_fwd"
        internal const val KEY_JUMP_BACK = "jump_back"
        internal const val JUMP_DEFAULT = 10
        /** Готовый ряд чисел прыжка: выбирать из списка незрячему дешевле, чем
         *  вводить число с клавиатуры, а нужны всё равно круглые значения. */
        internal val JUMP_STEPS = intArrayOf(1, 2, 3, 5, 10, 15, 20, 30, 50)

        /** Сколько предложений отматывать за раз: [forward] — «вперёд» или «назад». */
        internal fun jumpCount(prefs: SharedPreferences, forward: Boolean): Int =
            prefs.getInt(if (forward) KEY_JUMP_FWD else KEY_JUMP_BACK, JUMP_DEFAULT)

        /** «15 предложений» в правильной форме — общая для названий пункта палитры,
         *  строк настроек и пункта гарнитуры. */
        internal fun sentencesPhrase(ctx: Context, n: Int): String =
            ctx.qtyPlural(R.plurals.sentences_n, n)

        // msg2695/2699: долгое нажатие кнопки «▶» (играть/пауза). Значение pref — одна
        // из PLAY_LONG_*. По умолчанию PLAY_LONG_SLEEP — долгое нажатие открывает
        // диалог «Таймер сна» (сэкономленная кнопка). Настройка живёт в разделе
        // «Управление» (там, где остальные назначаемые кнопки).
        internal const val KEY_PLAY_LONG = "play_long"
        internal const val PLAY_LONG_OFF = "off"
        internal const val PLAY_LONG_SLEEP = "sleep"

        // Назначаемые свайпы влево/вправо (#77). Значение pref — id действия;
        // палитра [GESTURE_ACTIONS] общая для диспетчера в ридере и экрана
        // «Жесты» в настройках.
        internal const val KEY_GESTURE_LEFT = "gesture_left"
        internal const val KEY_GESTURE_RIGHT = "gesture_right"
        internal const val G_PREV_SENT = "prev_sent"
        internal const val G_NEXT_SENT = "next_sent"
        internal const val G_PREV_PARA = "prev_para"
        internal const val G_NEXT_PARA = "next_para"
        internal const val G_PREV_CH = "prev_ch"
        internal const val G_NEXT_CH = "next_ch"
        // msg5220: три уровня шага «глава» — раздел (крупные части), глава (без
        // вложенных подразделов), заголовок (все, включая вложенные).
        internal const val G_PREV_MAJOR = "prev_major"
        internal const val G_NEXT_MAJOR = "next_major"
        internal const val G_PREV_HEADER = "prev_header"
        internal const val G_NEXT_HEADER = "next_header"

        /** Шаг по разделителям-подзаголовкам: «* * *», «— — —», «...»
         *  (26.09.2026). Нужен там, где в файле нет глав, а границы между
         *  рассказами или анекдотами помечены только такой строкой. */
        internal const val G_PREV_SUB = "prev_sub"
        internal const val G_NEXT_SUB = "next_sub"
        // msg5234: прыжок — шаг сразу на N предложений (число из настроек).
        internal const val G_PREV_SENT_N = "prev_sent_n"
        internal const val G_NEXT_SENT_N = "next_sent_n"
        internal const val G_NONE = "none"
        internal const val G_PLAY = "play"
        internal const val G_PAUSE = "pause"
        internal const val G_REPEAT = "repeat"
        internal const val G_POSITION = "position"
        internal const val G_SPEED_UP = "speed_up"
        internal const val G_SPEED_DOWN = "speed_down"
        internal const val G_TOC = "toc"
        internal const val G_BOOKMARKS = "bookmarks"
        internal const val G_ADD_BM = "add_bm"

        /** Палитра действий для свайпов и кнопок читалки (msg5220): id → строка.
         *  Имя кнопки для скринридера берётся отсюда же — «кнопка называется тем,
         *  что она делает», поэтому список — единственный источник слов. */
        internal val GESTURE_ACTIONS: List<Pair<String, Int>> = listOf(
            G_NEXT_CH to R.string.g_action_next_ch,
            G_PREV_CH to R.string.g_action_prev_ch,
            G_NEXT_MAJOR to R.string.g_action_next_major,
            G_PREV_MAJOR to R.string.g_action_prev_major,
            G_NEXT_HEADER to R.string.g_action_next_header,
            G_PREV_HEADER to R.string.g_action_prev_header,
            G_NEXT_SUB to R.string.g_action_next_sub,
            G_PREV_SUB to R.string.g_action_prev_sub,
            G_NEXT_SENT to R.string.g_action_next_sent,
            G_PREV_SENT to R.string.g_action_prev_sent,
            // msg5234: прыжок — рядом с соседями по смыслу (шаг по предложениям),
            // число в названии подставляется при показе списка (gestureActionLabel).
            G_NEXT_SENT_N to R.string.g_action_next_sent_n,
            G_PREV_SENT_N to R.string.g_action_prev_sent_n,
            G_NEXT_PARA to R.string.g_action_next_para,
            G_PREV_PARA to R.string.g_action_prev_para,
            G_PLAY to R.string.g_action_play,
            G_PAUSE to R.string.g_action_pause,
            G_REPEAT to R.string.g_action_repeat,
            G_POSITION to R.string.g_action_position,
            G_SPEED_UP to R.string.g_action_speed_up,
            G_SPEED_DOWN to R.string.g_action_speed_down,
            G_TOC to R.string.g_action_toc,
            G_BOOKMARKS to R.string.g_action_bookmarks,
            G_ADD_BM to R.string.g_action_add_bm,
            G_NONE to R.string.g_action_none,
        )

        /** Четыре кнопки читалки: короткое действие (msg5220) и долгое (msg5266).
         *  По умолчанию короткие — как было исстари (верхние шагают по заголовкам,
         *  нижние по предложениям), долгие выключены: пока человек сам не назначит,
         *  долгое нажатие ничего не делает и не удивляет. */
        internal val READER_BUTTONS: List<ReaderButton> = listOf(
            ReaderButton(
                KEY_BTN_PREV_CH, G_PREV_HEADER, KEY_BTN_PREV_CH_LONG, G_NONE,
                R.string.btn_pos_top_left, KEY_UI_PREV_CH,
            ),
            ReaderButton(
                KEY_BTN_NEXT_CH, G_NEXT_HEADER, KEY_BTN_NEXT_CH_LONG, G_NONE,
                R.string.btn_pos_top_right, KEY_UI_NEXT_CH,
            ),
            ReaderButton(
                KEY_BTN_PREV_SENT, G_PREV_SENT, KEY_BTN_PREV_SENT_LONG, G_NONE,
                R.string.btn_pos_bottom_left, KEY_UI_PREV_SENT,
            ),
            ReaderButton(
                KEY_BTN_NEXT_SENT, G_NEXT_SENT, KEY_BTN_NEXT_SENT_LONG, G_NONE,
                R.string.btn_pos_bottom_right, KEY_UI_NEXT_SENT,
            ),
        )

        /** Действие кнопки читалки на короткое нажатие (или значение по умолчанию). */
        internal fun readerButtonAction(prefs: SharedPreferences, b: ReaderButton): String =
            prefs.getString(b.key, b.def) ?: b.def

        /** Действие кнопки читалки на долгое нажатие (msg5266). */
        internal fun readerButtonLongAction(prefs: SharedPreferences, b: ReaderButton): String =
            prefs.getString(b.longKey, b.longDef) ?: b.longDef

        /** Имя кнопки читалки для скринридера (msg5220): строка действия, а если
         *  такое же действие стоит ещё на одной кнопке — с местом на конце
         *  («Оглавление, верхняя левая»). Иначе человек слышит два одинаковых
         *  имени и не понимает, где именно стоит. */
        internal fun readerButtonName(
            ctx: Context,
            prefs: SharedPreferences,
            b: ReaderButton,
        ): String {
            val act = readerButtonAction(prefs, b)
            val label = gestureActionLabel(ctx, prefs, act)
            val twin = READER_BUTTONS.any { it !== b && readerButtonAction(prefs, it) == act }
            return if (twin) ctx.getString(R.string.btn_name_with_pos, label, ctx.getString(b.posRes))
            else label
        }

        /** Название действия из палитры — то, что человек слышит в списке и на
         *  кнопке (msg5220). У прыжка (msg5234) в название подставляется число
         *  из настроек, поэтому это не голая строка ресурса, а функция: список
         *  показывается в момент открытия, и число в нём всегда актуальное. */
        internal fun gestureActionLabel(ctx: Context, prefs: SharedPreferences, act: String): String {
            val res = GESTURE_ACTIONS.firstOrNull { it.first == act }?.second ?: return ""
            return when (act) {
                G_NEXT_SENT_N -> ctx.getString(res, sentencesPhrase(ctx, jumpCount(prefs, true)))
                G_PREV_SENT_N -> ctx.getString(res, sentencesPhrase(ctx, jumpCount(prefs, false)))
                else -> ctx.getString(res)
            }
        }

        /** Короткая видимая надпись на кнопке — по её действию (msg5220). Прыжок
         *  подписывается числом («+15»/«−15», msg5234): длинное название растянуло
         *  бы кнопку за прежнюю ширину (msg2431). */
        internal fun actionShort(ctx: Context, prefs: SharedPreferences, act: String): String =
            when (act) {
                G_NEXT_SENT_N -> ctx.getString(
                    R.string.btn_short_jump_next, jumpCount(prefs, true),
                )
                G_PREV_SENT_N -> ctx.getString(
                    R.string.btn_short_jump_prev, jumpCount(prefs, false),
                )
                else -> ctx.getString(actionShortRes(act))
            }

        /** Ресурс короткой надписи для действий без подстановки (msg5220). */
        internal fun actionShortRes(act: String): Int = when (act) {
            G_PREV_SENT -> R.string.btn_short_prev_sent
            G_NEXT_SENT -> R.string.btn_short_next_sent
            G_PREV_PARA -> R.string.btn_short_prev_para
            G_NEXT_PARA -> R.string.btn_short_next_para
            G_PREV_CH -> R.string.btn_short_prev_ch
            G_NEXT_CH -> R.string.btn_short_next_ch
            G_PREV_MAJOR -> R.string.btn_short_prev_major
            G_NEXT_MAJOR -> R.string.btn_short_next_major
            G_PREV_HEADER -> R.string.btn_short_prev_header
            G_NEXT_HEADER -> R.string.btn_short_next_header
            G_PREV_SUB -> R.string.btn_short_prev_sub
            G_NEXT_SUB -> R.string.btn_short_next_sub
            G_PLAY -> R.string.btn_short_play
            G_PAUSE -> R.string.btn_short_pause
            G_REPEAT -> R.string.btn_short_repeat
            G_POSITION -> R.string.btn_short_position
            G_SPEED_UP -> R.string.btn_short_speed_up
            G_SPEED_DOWN -> R.string.btn_short_speed_down
            G_TOC -> R.string.btn_short_toc
            G_BOOKMARKS -> R.string.btn_short_bookmarks
            G_ADD_BM -> R.string.btn_short_add_bm
            else -> R.string.btn_short_none
        }
    }
}
