package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.Voice
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import androidx.appcompat.widget.SwitchCompat
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.content.edit

/** Сколько времени снимок списка голосов считаем свежим (30.10.2026). Меньше
 *  этого срока второй раз к движку не ходим: заход в панель голоса сразу за
 *  касанием строки не должен стоить двух вопросов к движку. */
private const val VOICES_FRESH_MS = 5000L

/** Дольше этого движок список голосов думать не должен — тогда говорим вслух,
 *  что список читается (см. [VoicePicker.askVoices]). */
private const val VOICES_SLOW_MS = 700L

/** Сколько раз переспросить движок о списке голосов, прежде чем открыть список
 *  по тому, что есть (см. [VoicePicker.waitVoices]). */
private const val VOICE_WAIT_TRIES = 4

/** Набор «Голос чтения» — ОДИН код на читалку и Настройки (msg5610/msg5614/
 *  msg5618). Сергей упёрся в то, что в читалке строки движка/языка/голоса
 *  объявлялись «кнопкой», а в Настройках — обычными строками, а «Прослушать»
 *  значило в двух местах разное. Поэтому порядок, подписи, элементы и списки
 *  живут здесь, а хост (читалка или Настройки) отвечает только за то, КОГДА
 *  выбор попадёт в настройки: читалка пишет при закрытии панели (там галочка
 *  «Запомнить для этой книги», #55/msg2669), Настройки — сразу.
 *
 *  Состав набора: «Читать/Пауза» (msg5632: образцов голоса нет, кнопка
 *  запускает чтение книги), три строки-значения, галочка «Запомнить для текущей
 *  книги». Ползунки (скорость/тон/громкость) — у хостов свои, они и раньше были
 *  одинаковы по подписям; набор ставится между ними одинаково в обоих местах. */
class VoicePicker(
    private val ctx: Context,
    private val prefs: SharedPreferences,
    private val host: Host,
    /** Чей голос настраивает набор: основной или репликовый (26.09.2026).
     *  Строки, списки и подписи одни и те же — разница только в том, куда
     *  пишется выбор. Так и получается «один интерфейс», как просил Серж. */
    private val target: Target = Target.MAIN,
) {

    enum class Target { MAIN, REPLY }

    /** Уже спросили у движка список голосов и ждём ответ (24.10.2026).
     *  Спрашиваем в стороне — см. [refresh]: на главном потоке этот запрос
     *  вешал окно, и Android предлагал «закрыть или подождать». */
    private var askingVoices = false

    /** Когда список голосов спрашивали у движка в последний раз (30.10.2026).
     *
     *  Зачем: [SpeechPlayer.voices] — СНИМОК, сделанный при запуске движка. Голоса
     *  человек может добавлять САМОМУ движку (у TeraTTS голос кладётся вав-файлом
     *  и появляется в движке сам), и наш снимок от этого не менялся: в списке
     *  оставались прежние голоса, пока движок не перевыберут (перевыбор поднимает
     *  движок заново — только тогда снимок и перечитывался). Теперь список
     *  перечитывается при КАЖДОМ заходе в голоса, а частые перерисовки строк — нет
     *  (см. [askVoices], [VOICES_FRESH_MS]). */
    private var voicesAskedAtMs = 0L

    /** Ключи настроек: у реплик свои голос, движок и язык. */
    private val keyEngine: String
        get() = if (target == Target.REPLY) MainActivity.KEY_REPLY_ENGINE else MainActivity.KEY_ENGINE
    private val keyLang: String
        get() = if (target == Target.REPLY) MainActivity.KEY_REPLY_LANG else MainActivity.KEY_VOICE_LANG
    /** Что хост даёт набору и что получает от него. */
    interface Host {
        /** Плеер для списков. У читалки он всегда готов; в Настройках без книги
         *  поднимается временный и гасится после закрытия списка — поэтому
         *  запрос асинхронный, как прежний withVoiceEngine. */
        fun withPlayer(titleRes: Int, onReady: (SpeechPlayer, Boolean) -> Unit)

        /** Живой плеер, если он уже есть, — только для подписей строк. */
        fun playerOrNull(): SpeechPlayer?

        /** Книга открыта: есть что читать и за чем запоминать. */
        fun hasBook(): Boolean
        fun isPlaying(): Boolean
        fun togglePlay()

        /** Текущий голос: у книги он может быть свой, не из настроек. */
        fun currentVoice(): String?

        /** Текущий движок — тот, что выбран в наборе ПРЯМО СЕЙЧАС (в панели
         *  читалки он ещё не записан в настройки до закрытия панели). Образец
         *  голоса обязан звучать им, иначе после смены движка звучит прежний
         *  (жалоба Сержа 07.12.2026, журнал 01:59). */
        fun currentEngine(): String?

        /** Галочка «Запомнить для текущей книги». */
        fun rememberChecked(): Boolean
        fun rememberChanged(checked: Boolean)

        /** Выбор принят — хост решает, куда и когда его записать. [lang] —
         *  язык, который был открыт в списке голосов (нужен, чтобы не затереть
         *  выбранный руками язык выбором голоса из запасного языка). */
        fun engineApplied(pkg: String)
        fun voiceApplied(v: Voice, lang: String?)
        fun langApplied(code: String)

        /** Перерисовать строки хоста (Настройки пересобирают раздел). */
        fun redraw()
        fun toast(msg: String)

        /** Открыть окно «Чтение по ролям» — одно на оба входа (26.09.2026).
         *  Строка «По ролям» в наборе только ведёт туда; сама настройка живёт
         *  в этом окне, чтобы не дублироваться. */
        fun openReplyWindow()

        /** Галочка «Чтение по ролям» переключена (29.09.2026, просьба Сержа:
         *  «свайпом зашёл на роли, следующим свайпом галочка — включено или
         *  выключено»). Хост отдаёт режим живому плееру и перечитывает текущее
         *  предложение, чтобы разница была слышна сразу. */
        fun replyToggled(on: Boolean)

        /** Ручной способ чтения для пары «движок + голос» ([ReadWay]) — 29.10.2026.
         *  Хост знает, какая пара выбрана СЕЙЧАС (у книги может быть свой голос). */
        fun readWay(): Int

        /** Человек выбрал способ вручную: запомнить НАВСЕГДА для этой пары и
         *  применить. В читалке — применить сразу, в Настройках — к живому плееру. */
        fun readWayChanged(way: Int)

        /** «Пауза между предложениями» изменена (только в файловом способе). */
        fun pauseKeepChanged(ms: Int)
    }

    val playRow: Button = actionRow()
    val engineRow: Button = valueRow()
    val langRow: Button = valueRow()
    val voiceRow: Button = valueRow()

    /** «Как читать» (29.10.2026, просьба Сержа: «убрать автоматизацию, чтобы я сам
     *  для движка настроил и запомнил навсегда»). Строка стоит СРАЗУ ПОД голосом:
     *  способ выбирается на пару «движок + голос», и человек должен видеть, к
     *  какой паре он относится. Только в читалке и в Настройках (не у реплик). */
    val readWayRow: Button = valueRow()

    /** «Пауза между предложениями» — видна ТОЛЬКО при способе «Файлами»: при
     *  чтении голосом движка паузы ставит сам движок, и ручка там ничего не
     *  значит (решение Сержа 29.10.2026). */
    val pauseRow: Button = valueRow()

    /** Реплики другим голосом (26.09.2026): одна строка-ПЕРЕХОД в своё окно
     *  «Чтение по ролям». Так решено Сержем 26.09.2026: настройка живёт в одном
     *  месте, а в общем списке голоса остаётся короткая строка со значением —
     *  иначе до книжных ползунков приходилось бы слушать шесть строк реплик. */
    val replyRow: Button = valueRow()

    /** Галочка «Чтение по ролям» (29.09.2026, просьба Сержа).
     *
     *  Зачем при живой строке выше. Строка «По ролям» — это ЗНАЧЕНИЕ и вход в
     *  окно настройки; чтобы переключить режим, приходилось заходить в окно и
     *  выбирать там «Режим». Теперь сразу под строкой стоит галочка: свайп со
     *  строки попадает на неё, и одно касание включает или выключает роли.
     *  Состояние диктор называет сам («отмечено» / «не отмечено») — своего
     *  «включено» мы не добавляем, иначе состояние звучало бы дважды.
     *
     *  Места в панели хватает: она прокручивается, а галочка встаёт сразу под
     *  строкой «По ролям», третьей строкой набора. */
    val replyCheck: SwitchCompat = SwitchCompat(ctx).apply {
        text = ctx.getString(R.string.voice_reply_check)
        textSize = 17f
        isChecked = prefs.getBoolean(MainActivity.KEY_REPLY_ON, false)
        setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
    }

    /** Язык, открытый в списке голосов. Это ФИЛЬТР списка, а не настройка:
     *  по умолчанию — язык, выбранный Сергеем руками (msg5622), иначе язык
     *  текущего голоса. */
    private var pickLang: String? = null

    /** Язык выбран РУКАМИ в списке языков (29.10.2026): значит, строку «Язык»
     *  больше не подтягиваем за голосом, пока человек не выберет другой голос.
     *  Без этого признака ручной выбор языка-фильтра сбрасывался бы при каждой
     *  перерисовке. */
    private var langPickedByUser = false

    /** Собрать набор в контейнер: кнопка чтения/образца, строка «По ролям» и
     *  три строки-значения. У репликовой цели строки свои, «По ролям» не нужна. */
    fun build(parent: LinearLayout) {
        attach()
        if (target == Target.MAIN) {
            // «Читать» и «По ролям» — одной строкой, двумя кнопками рядом
            // (26.09.2026, просьба Сержа: «каждая кнопка на своей строчке —
            // очень»). Для диктора это по-прежнему две кнопки, просто список
            // короче на строку.
            parent.addView(playRow)
        } else {
            parent.addView(playRow)
        }
        // Движок, язык и голос — тремя строками, как было (26.09.2026: пробовали
        // одной строкой тремя кнопками, Серж вернул строки — они переносятся
        // сами и не режутся на крупном шрифте).
        parent.addView(engineRow)
        parent.addView(langRow)
        parent.addView(voiceRow)
        // 29.10.2026: способ чтения и пауза НЕ здесь — они идут ниже ползунков
        // ([wayBlock]): просьба Сержа «сначала голоса, настройка голосов,
        // ползунки, а потом уже переключатели, как читать».
        resetLang()
        refresh()
    }

    /** Переключатели «Как читать» и «Пауза между предложениями» — блоком ПОД
     *  ползунками (29.10.2026, просьба Сержа: «сначала голоса, потом ползунки, а
     *  потом уже переключатели, как читать»).
     *
     *  Ставит его хозяин набора, а не [build]: порядок у читалки и у Настроек один
     *  и тот же — движок, язык, голос, скорость, тон, громкость, и только после
     *  них способ чтения. У реплик этих строк нет: путь чтения один на книгу. */
    fun wayBlock(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        addView(
            readWayRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            pauseRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    /** Строка прямой речи и её галочка для НИЗА набора (29.09.2026, просьба
     *  Сержа: «строчка переключения и рядом в этой же строчке галочка», и
     *  поставить её вниз, а не под «Читать»).
     *
     *  Сначала кнопка-значение «Прямая речь» (она же вход в окно настройки голоса
     *  и движка прямой речи), под ней галочка включения. Диктор обходит их двумя
     *  остановками подряд: сначала значение, следом флажок с состоянием.
     *
     *  30.09.2026, важная правка: было В ОДНУ СТРОКУ (кнопка слева, галочка
     *  справа), и после переименования галочки в «Читать прямую речь другим
     *  голосом» она стала шире самой строки: чекбокс в горизонтальном
     *  LinearLayout меряется по своему тексту и забрал всю ширину, а кнопке с
     *  весом 1 осталось ноль — строка входа в окно просто исчезла (Серж: «войти
     *  в это окно настройки не могу, потому что пропала строчка входа»). Теперь
     *  две отдельные строки: каждая занимает всю ширину и не зависит от длины
     *  чужого текста — при «очень крупном» размере шрифта это единственный
     *  надёжный вариант.
     *
     *  Ставит блок ХОЗЯИН набора, а не [build]: место в наборе у читалки и у
     *  Настроек одно и то же — сразу под ползунками, перед строкой словаря. */
    fun replyBlock(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        addView(
            replyRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            replyCheck,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    /** Развесить слушателей. Отдельно от [build]: окно реплик ставит те же
     *  строки в своём порядке (между ними встаёт переключатель режима). */
    fun attach() {
        engineRow.setOnClickListener { pickEngine() }
        // 30.10.2026: перед списком языков и голосов перечитываем голоса у
        // движка — голоса добавляются самому синтезатору (см. [askVoices]).
        langRow.setOnClickListener { refreshThen { pickLangList() } }
        voiceRow.setOnClickListener { refreshThen { pickVoice() } }
        readWayRow.setOnClickListener { pickReadWay() }
        pauseRow.setOnClickListener { pickPauseKeep() }
        replyRow.setOnClickListener { host.openReplyWindow() }
        if (target == Target.MAIN) {
            replyCheck.setOnCheckedChangeListener { _, checked ->
                // Тихо, без своего объявления: состояние назовёт сам флажок
                // («отмечено» / «не отмечено»), как у правил словаря.
                if (replyCheckSync) return@setOnCheckedChangeListener
                prefs.edit { putBoolean(MainActivity.KEY_REPLY_ON, checked) }
                refresh()
                host.replyToggled(checked)
            }
        }
    }

    /** Обновляем флажок из настроек: режим могли переключить и в окне «Реплики».
     *  [replyCheckSync] гасит слушателя на время нашей же записи — иначе
     *  переключение из окна выглядело бы новым выбором и дёргало чтение. */
    private var replyCheckSync = false

    fun syncReplyCheck() {
        if (target != Target.MAIN) return
        replyCheckSync = true
        replyCheck.isChecked = prefs.getBoolean(MainActivity.KEY_REPLY_ON, false)
        replyCheckSync = false
    }

    /** Галочка «Запомнить для текущей книги» с подсказкой под ней. Книги нет —
     *  галочке не за что держаться, и она не появляется вовсе. */
    fun addRemember(parent: LinearLayout) {
        if (!host.hasBook()) return
        val cb = SwitchCompat(ctx).apply {
            text = ctx.getString(R.string.voice_remember_book)
            contentDescription = ctx.getString(R.string.voice_remember_book_cd)
            textSize = 16f
            isChecked = host.rememberChecked()
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        row.addView(cb)
        parent.addView(row)
        // #55 (msg2669): статичная подсказка под галочкой — что будет с выбранным
        // голосом при закрытии панели. Одна фраза на обе стороны, чтобы незрячему
        // не приходилось угадывать по названию галочки (msg2659/msg2671).
        parent.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.voice_remember_hint)
            textSize = 14f
            setTextColor(Palette.DIM)
            setPadding(dp(4f), 0, dp(4f), dp(8f))
        })
        cb.setOnCheckedChangeListener { _, checked -> host.rememberChanged(checked) }
    }

    /** Спросить у движка СВЕЖИЙ список голосов и только потом звать [then].
     *
     *  30.10.2026, просьба Сержа: «добавил в TeraTTS третий голос, а в читалке
     *  по-прежнему два — надо перевыбирать движок». Причина: [SpeechPlayer.voices]
     *  — снимок, сделанный при запуске движка; перечитывали мы его, только когда
     *  снимок был ПУСТ. Голос, добавленный самому движку (TeraTTS собирает голоса
     *  из вав-файлов), движок отдаёт сразу — а мы у него не спрашивали. Поэтому и
     *  помогало перевыбрать движок: там движок поднимается заново, и снимок
     *  делается новый. Теперь список перечитывается при каждом заходе в голоса.
     *
     *  Вопрос уходит в сторону ([SpeechPlayer.refreshVoices]) — главный поток не
     *  стоит (24.10 на этом вешалось окно). Если список ждут у экрана (человек
     *  коснулся строки «Голос» или «Язык», [announce]), а движок думает долго
     *  ([VOICES_SLOW_MS]), говорим вслух «читаю список голосов…»: незрячему
     *  молчание после касания кажется несработавшим касанием. Фоновая перечитка
     *  строк ([refresh]) молчит: там ждать ничего не надо. */
    private fun askVoices(p: SpeechPlayer, announce: Boolean = false, then: () -> Unit) {
        voicesAskedAtMs = SystemClock.elapsedRealtime()
        askingVoices = true
        val before = p.voices.size
        val slow = Runnable {
            if (askingVoices) host.toast(ctx.getString(R.string.voice_list_loading))
        }
        if (announce) main.postDelayed(slow, VOICES_SLOW_MS)
        p.refreshVoices {
            main.removeCallbacks(slow)
            askingVoices = false
            val after = p.voices.size
            if (after != before) {
                // Строка для разборов: голоса движка правда изменились (человек
                // добавил или убрал голос в самом синтезаторе).
                Diag.log(ctx, "tts", "список голосов движка обновлён: было $before, стало $after")
            }
            then()
        }
    }

    /** Перед списком голосов и языков перечитать список у движка (см. [askVoices]).
     *  Свежий снимок второй раз не спрашиваем: панель уже спросила его при
     *  открытии, а лишний вопрос к движку — это ожидание перед списком.
     *
     *  Если вопрос уже в пути (панель только что открыли), ждём его ответ, а не
     *  открываем список по старому снимку: иначе жалоба «в списке прежние голоса»
     *  возвращалась бы через ту же щель. Ожидание ограничено ([VOICES_SLOW_MS] ×
     *  несколько), после — показываем как есть. */
    private fun refreshThen(attempt: Int = 0, then: () -> Unit) {
        val p = host.playerOrNull()
        if (p != null && p.isReady && askingVoices && attempt < 8) {
            main.postDelayed({ refreshThen(attempt + 1, then) }, 150)
            return
        }
        val fresh = SystemClock.elapsedRealtime() - voicesAskedAtMs <= VOICES_FRESH_MS
        if (p != null && p.isReady && !fresh) askVoices(p, announce = true, then = then) else then()
    }

    /** Писать в строку только если текст ДЕЙСТВИТЕЛЬНО изменился.
     *
     *  20.12.2026, просьба Сержа: «переключатель читает эту строчку заново, а надо
     *  просто „включено“ или „выключено“». Причина не в самом переключателе, а в
     *  [refresh]: после любого изменения он переставлял текст ВСЕХ строк набора,
     *  а диктор читает замену текста как изменение экрана и перечитывал соседнюю
     *  строку поверх состояния флажка. Если текст тот же — узел не трогаем. */
    private fun setRowText(v: TextView, text: CharSequence) {
        if (v.text != text) v.text = text
    }

    /** То же для описания для диктора: та же причина. */
    private fun setRowDesc(v: TextView, desc: CharSequence) {
        if (v.contentDescription != desc) v.contentDescription = desc
    }

    /** Перерисовать подписи строк и кнопки чтения из текущего состояния. */
    fun refresh() {
        // Строка словаря стоит внизу, и её состояние живёт в своём окне: без
        // этого она говорила бы «выключен» и после включения.
        dictRowView?.let { setRowText(it, withHintText(ctx.getString(R.string.dict_row), dictValue())) }
        val p = host.playerOrNull()
        val voices = p?.voices ?: emptyList()
        // 24.10.2026: список голосов спрашиваем В СТОРОНЕ. Прежде его спрашивали
        // прямо отсюда, на главном потоке, — и на медленном движке окно висело
        // 5-7 секунд, а телефон предлагал «закрыть или подождать» (журнал
        // зависаний 24.10: главный поток стоял в TextToSpeech.getVoices). Пока
        // список не приехал, строки говорят «читаю список голосов…».
        //
        // 30.10.2026: спрашиваем не только когда снимок ПУСТ, но и когда он
        // устарел, — иначе добавленный в движке голос не появлялся вовсе
        // (см. [voicesAskedAtMs]).
        if (p != null && p.isReady && !askingVoices &&
            (voices.isEmpty() || SystemClock.elapsedRealtime() - voicesAskedAtMs > VOICES_FRESH_MS)
        ) {
            askVoices(p) { refresh() }
        }
        // Движок: у реплик он свой и берётся из настроек реплик — живого плеера
        // у чужого движка может и не быть.
        val pkg = if (target == Target.REPLY) {
            prefs.getString(keyEngine, null)
        } else {
            p?.enginePackage ?: p?.defaultEngine ?: prefs.getString(keyEngine, null)
        }
        val engineName = p?.engines?.firstOrNull { it.first == pkg }?.second
            ?: pkg?.let { appLabel(it) }
            ?: ctx.getString(R.string.voice_engine_system)

        // Голос не выбран (только что сменили движок) — открываем русский, а если
        // движок его не знает, первый по алфавиту: список голосов не должен
        // показывать все языки сразу. Заодно тут оседает язык, выбранный руками,
        // если движок его знает (msg5622) — строка «Язык» не должна показывать
        // язык, голосов которого у движка нет.
        if (voices.isNotEmpty()) {
            // 29.10.2026: строка «Язык» должна показывать язык ВЫБРАННОГО ГОЛОСА.
            // Жалоба по скриншоту (второй заход): «язык русский, а голос
            // белорусский». Причина — расхождение в том, ЧЕЙ голос считаем
            // выбранным: строка «Голос» показывает голос из памяти движка
            // ([voiceText]), а язык брался только у живого выбора плеера, которого
            // в момент открытия панели ещё нет. Поэтому обе строки спрашивают
            // ОДИН источник — [shownVoice].
            val voiceLang = shownVoice(voices, pkg)?.let { VoicePick.codeOf(it) }
            pickLang = if (!langPickedByUser && voiceLang != null) {
                voiceLang
            } else {
                VoicePick.pickLangFor(
                    voices, pickLang, shownVoice(voices, pkg)?.name ?: host.currentVoice()
                )
            }
        }
        val langText = if (voices.isEmpty()) {
            if (askingVoices) {
                // Список в пути — честнее сказать об этом, чем показывать
                // «язык не выбран» (см. refresh).
                ctx.getString(R.string.voice_list_loading)
            } else {
                // Плеера ещё нет (Настройки без книги) — показываем просто язык.
                pickLang?.let { VoicePick.langLabel(it) } ?: ctx.getString(R.string.voice_lang_unset)
            }
        } else {
            pickLang?.let { VoicePick.langTitle(ctx, it, VoicePick.voicesOf(voices, it).size) }
                ?: ctx.getString(R.string.no_voices)
        }
        val voiceText = voiceText(voices, pkg, host.currentVoice())

        setRowText(engineRow, ctx.getString(R.string.voice_row_value, ctx.getString(R.string.voice_engine_row), engineName))
        setRowText(langRow, ctx.getString(R.string.voice_row_value, ctx.getString(R.string.voice_lang_row), langText))
        setRowText(voiceRow, ctx.getString(R.string.voice_row_value, ctx.getString(R.string.voice_voice_row), voiceText))
        if (target == Target.MAIN) {
            // 29.10.2026: ручной способ чтения этой пары. Строка всегда на виду —
            // иначе из файлового способа некуда вернуться.
            val way = host.readWay()
            setRowText(
                readWayRow,
                ctx.getString(R.string.voice_row_value, ctx.getString(R.string.read_way_row), ReadWay.label(way)),
            )
            // Пауза между предложениями имеет смысл только в файловом способе:
            // при чтении голосом движка паузы ставит сам движок.
            pauseRow.visibility = if (way == ReadWay.FILE) View.VISIBLE else View.GONE
            if (way == ReadWay.FILE) {
                setRowText(
                    pauseRow,
                    ctx.getString(
                        R.string.voice_row_value,
                        ctx.getString(R.string.pause_keep_title),
                        pauseKeepLabel(),
                    ),
                )
            }
        }
        if (target == Target.MAIN) {
            // На экране подпись короткая — строка делится с «Читать»; всё
            // состояние уходит в описание для диктора, и он читает его целиком.
            setRowText(replyRow, ctx.getString(R.string.voice_reply_row))
            setRowDesc(
                replyRow,
                ctx.getString(
                    R.string.voice_row_value,
                    ctx.getString(R.string.voice_reply_row),
                    replyValueText(),
                ),
            )
            // Галочка переключается и из окна «Реплики» — состояние берём из
            // настроек, а не из нажатия.
            syncReplyCheck()
        }
        refreshPlayLabel()
    }

    /** Значение строки-перехода: режим и, если он включён, каким голосом читают
     *  реплики. Строка — это запись, а не догадка: показываем ровно то, что
     *  выбрано, даже если движка сейчас рядом нет. */
    private fun replyValueText(): String {
        if (!prefs.getBoolean(MainActivity.KEY_REPLY_ON, false)) {
            return ctx.getString(R.string.voice_reply_off)
        }
        val voice = prefs.getString(MainActivity.KEY_REPLY_VOICE, null)
        return if (voice == null) {
            ctx.getString(R.string.voice_reply_other)
        } else {
            ctx.getString(R.string.voice_reply_other) + ", " + voice
        }
    }

    /** Что писать в строке «Голос» (msg5726). Показываем только то, что этот
     *  движок и правда прочтёт: выбранный голос, если он его знает, иначе голос,
     *  запомненный за этим движком (он и зазвучит), иначе честное «читает сам
     *  движок». Имени чужого голоса в строке нет: движок его не знает, и подпись
     *  врала бы — Сергей видел ровно это (msg5722: движок VIKTORIUS, а в строке
     *  голос прошлого движка, microsoft_ru-RU-DariyaNeural). */
    /** Голос, который реально будет читать, — ТОТ ЖЕ, что показан в строке «Голос».
     *
     *  29.10.2026 (второй заход по жалобе «язык русский, а голос белорусский»).
     *  Живой выбор плеера ([Host.currentVoice]) появляется не сразу: панель могут
     *  открыть раньше, чем плеер применил записанный голос. Тогда строка «Голос»
     *  берёт голос из памяти движка ([voiceText]), а строка «Язык» брала пустоту и
     *  показывала прежний язык из настроек. Обе строки обязаны смотреть сюда. */
    private fun shownVoice(voices: List<Voice>, pkg: String?): Voice? {
        host.currentVoice()?.let { name -> voices.firstOrNull { it.name == name }?.let { return it } }
        if (target == Target.REPLY) return null
        val remembered = MainActivity.voiceForEngine(prefs, pkg) ?: return null
        return voices.firstOrNull { it.name == remembered }
    }

    private fun voiceText(voices: List<Voice>, pkg: String?, chosen: String?): String {
        // Реплики: голос показываем из СВОИХ настроек. За движком его не
        // запоминаем — у реплик одна запись, и она видна как есть.
        if (target == Target.REPLY) {
            if (voices.isEmpty()) return chosen ?: ctx.getString(R.string.voice_engine_reads)
            val v = voices.firstOrNull { it.name == chosen }
            return v?.let { VoicePick.voiceLabel(it) } ?: ctx.getString(R.string.voice_engine_reads)
        }
        // Список голосов не приехал — «ещё не знаю», а не «голоса нет» (msg3550):
        // судить не о чем, показываем записанное как есть.
        if (voices.isEmpty()) {
            // Движка не знаем вовсе (в настройках он ещё не выбран) — показываем
            // выбор как есть: приписать его чужому движку нечем.
            if (pkg == null) return chosen ?: ctx.getString(R.string.voice_engine_reads)
            // 0.4.86 (msg7027): движок знаем, а список его голосов ещё не приехал.
            // Раньше сюда попадал общий выбор — голос ПРЕЖНЕГО движка, и Сергей
            // видел ровно это: сменил движок, а строка «Голос» осталась прежней.
            // Показываем голос, запомненный за ЭТИМ движком (он и зазвучит), а нет
            // его — честное «читает сам движок».
            return MainActivity.voiceForEngine(prefs, pkg)
                ?: ctx.getString(R.string.voice_engine_reads)
        }
        val v = voices.firstOrNull { it.name == chosen }
            ?: voices.firstOrNull { it.name == MainActivity.voiceForEngine(prefs, pkg) }
            ?: return ctx.getString(R.string.voice_engine_reads)
        return if (VoicePick.codeOf(v) == pickLang) {
            VoicePick.voiceLabel(v)
        } else {
            // Голос выбран из другого языка, чем открыт список: показываем его
            // как есть и называем язык — выбор не пропадает молча.
            ctx.getString(
                R.string.voice_lang_other,
                VoicePick.voiceLabel(v),
                VoicePick.langLabel(VoicePick.codeOf(v)),
            )
        }
    }

    /** Подпись первой строки: она всегда означает одно — пробу голоса.
     *  Читалке подпись больше не меняет (29.11.2026): кнопку «Читать» отсюда
     *  убрали, чтение живёт на своём экране. Метод оставлен, потому что его
     *  зовут на каждый старт и паузу. */
    fun refreshPlayLabel() {
        playRow.text = ctx.getString(R.string.voice_preview_row)
    }

    /** С какого языка открывать списки: выбранный руками (msg5622), а если
     *  движка рядом нет — просто из настроек, как есть. Пересчитывать его по
     *  пустому списку голосов нельзя: в Настройках без книги движка нет вовсе,
     *  и записанный язык подменялся бы запасным на ровном месте. */
    fun resetLang() {
        // Панель открыли заново — список голосов спрашиваем у движка заново:
        // человек мог добавить голос самому синтезатору (см. [voicesAskedAtMs]).
        voicesAskedAtMs = 0L
        val p = host.playerOrNull()
        val want = prefs.getString(keyLang, null)
        // Свежий набор: ручного выбора языка в этом окне ещё не было — строка
        // «Язык» снова следует за выбранным голосом.
        langPickedByUser = false
        pickLang = if (p == null || p.voices.isEmpty()) {
            want
        } else {
            VoicePick.pickLangFor(p.voices, want, host.currentVoice())
        }
    }

    // ---------------- Списки ----------------

    private fun pickEngine() {
        host.withPlayer(R.string.voice_engine_row) { p, temp ->
            val engines = p.engines
            if (engines.isEmpty()) {
                host.toast(ctx.getString(R.string.no_engines))
                if (temp) p.shutdown()
                return@withPlayer
            }
            val defaultEngine = p.defaultEngine
            val cur = if (target == Target.REPLY) {
                prefs.getString(keyEngine, null) ?: p.enginePackage ?: defaultEngine
            } else {
                p.enginePackage ?: defaultEngine
            }
            val labels = engines.map { (pkg, label) ->
                if (pkg == defaultEngine) "$label (системный)" else label
            }.toTypedArray()
            val idx = engines.indexOfFirst { it.first == cur }.coerceAtLeast(0)
            // 0.4.82: переключились ли в этом диалоге. Нужно, чтобы НЕ гасить
            // временный плеер, пока переключение идёт (см. ниже).
            var switched = false
            val dlg = MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.voice_engine_row)
                .setSingleChoiceItems(labels, idx) { d, which ->
                    d.dismiss()
                    val pkg = engines[which].first
                    if (pkg == p.enginePackage) return@setSingleChoiceItems
                    switched = true
                    val wasEngine = p.enginePackage
                    host.toast(ctx.getString(R.string.voice_engine_switch))
                    // msg5726: уходящий движок забирает свой голос с собой.
                    // Без этой записи выбор, сделанный до смены движка, потерялся
                    // бы: у нового движка свой голос, и он переписал бы общий
                    // KEY_VOICE — вернувшись, человек искал бы голос заново.
                    val keep = host.currentVoice()
                    if (target == Target.MAIN && keep != null && p.voices.any { it.name == keep }) {
                        MainActivity.rememberVoiceForEngine(prefs, p.enginePackage, keep)
                    }
                    // Куда писать движок, решает хост: в читалке — при закрытии
                    // панели (#55/msg2669: выбор «до галочки» не должен
                    // заражать общие настройки), в Настройках — сразу.
                    host.engineApplied(pkg)
                    p.setEngine(pkg) { ok ->
                        if (!ok) {
                            // 0.4.76: отказ движка виден в журнале, а не только
                            // тостом — по нему и разбирается «переключается на
                            // системный».
                            Diag.log(
                                ctx, "tts",
                                "движок ${pkg ?: "системный"} не запустился — возвращаю прежний"
                            )
                            // 19.11.2026, решение Сержа («уберём совсем подмену»):
                            // на системный БОЛЬШЕ НЕ ПЕРЕКЛЮЧАЕМСЯ. Прежде отказ
                            // её движка уводил читалку на Google, и человек слышал
                            // «синтезатор сам переключился». Возвращаемся к ПРЕЖНЕМУ
                            // движку — это снова её выбор, а не подмена, — и говорим
                            // словами, что новый не запустился.
                            if (wasEngine != null) host.engineApplied(wasEngine)
                            p.setEngine(wasEngine) { _ ->
                                // Знак «это подмена» оставляем: значение в
                                // настройках уже вернули руками ([engineApplied]),
                                // а `MainActivity.persist*` не должны переписать
                                // его живым состоянием.
                                p.noteEngineSubstituted()
                                afterEngineChange(p, temp)
                            }
                            host.toast("Движок не запустился, вернул прежний")
                        } else {
                            // msg5604: движок сменили на ходу — перечитываем
                            // текущее предложение новым движком. Именно ЗДЕСЬ, а
                            // не в engineApplied: там движок ещё старый и готов,
                            // и перечитка ушла бы прежним голосом. Без книги
                            // restartAfterSwitch молчит. Реплик это не касается:
                            // смена движка РЕПЛИК книгу не перечитывает.
                            //
                            // 29.10.2026, то же правило, что у выбора голоса
                            // (просьба Сержа: «читается одно предложение и
                            // останавливается»): смена движка ставит чтение на
                            // паузу, а перечитка становится ПРОБОЙ одной фразы —
                            // иначе после смены книжка уезжала дальше сама.
                            if (target == Target.MAIN) {
                                if (ReaderEngine.playing) {
                                    ReaderEngine.pausePlayback(keepFocus = true)
                                }
                                ReaderEngine.restartAfterSwitch()
                            }
                            afterEngineChange(p, temp)
                        }
                    }
                }
                .setNegativeButton(R.string.toc_close, null)
                .create()
            dlg.show()
            // 0.4.82: временный плеер гасим только если переключения в этом
            // диалоге НЕ было. Найдено по журналу Сергея 24.09.2026: выбор пункта
            // списка закрывает диалог (`d.dismiss()`), а слушатель закрытия
            // срабатывает НЕ сразу — уже после того, как мы запустили новый
            // движок. `shutdown` гасил его прямо во время запуска: ответ движка
            // приходил с успехом, но `tts` был уже null — и мы объявляли движок
            // неисправным («org.nobody.multitts не запустился — возвращаю
            // системный»). Отсюда и «не переключается или переключается на
            // системный», и то, что у одного движка получалось, а у другого нет:
            // это гонка. После успешного переключения плеер гасит
            // [afterEngineChange], когда список голосов уже прочитан.
            if (temp) dlg.setOnDismissListener { if (!switched) p.shutdown() }
        }
    }

    /** Движок сменили: язык, выбранный руками, смену переживает (msg5622).
     *  Решаем это, когда движок отдал список голосов — список приезжает позже
     *  init (msg3550), а по пустому списку «у движка нет языка» было бы враньём.
     *  [temp] — плеер временный (без открытой книги): гасим его сами, когда
     *  работа сделана (см. [pickEngine]). */
    private fun afterEngineChange(p: SpeechPlayer, temp: Boolean) {
        ReaderEngine.whenVoicesReady(on = p) {
            val want = pickLang ?: prefs.getString(keyLang, null)
            pickLang = VoicePick.pickLangFor(p.voices, want, host.currentVoice())
            if (want != null && !VoicePick.hasLang(p.voices, want)) {
                host.toast(
                    ctx.getString(
                        R.string.voice_lang_lost,
                        VoicePick.langLabel(want),
                        VoicePick.langLabel(pickLang),
                    )
                )
            }
            applyEngineVoice(p)
            refresh()
            host.redraw()
            // 0.4.86 (msg7027): чужой движок отдаёт список голосов позже, чем мы
            // его ждали (whenVoicesReady сдаётся через три секунды). Тогда строка
            // «Голос» показывает честное «читает сам движок» — и осталась бы с ним
            // до пересборки раздела. Досматриваем живого плеера ещё раз: и выбор
            // доведём, и подпись. Временный (Настройки без книги) не трогаем —
            // его мы гасим сразу, и опрашивать нечего.
            if (!temp && p.voices.isEmpty()) {
                main.postDelayed({
                    applyEngineVoice(p)
                    refresh()
                    host.redraw()
                }, 2000)
            }
            if (temp) p.shutdown()
        }
    }

    /** Какой голос зазвучит у нового движка (msg5726). Годится то, что движок
     *  знает: сперва текущий выбор (он и был в силе), иначе голос, запомненный
     *  за ЭТИМ движком, — он и вернётся, когда движок вернётся. Если не годится
     *  ничего, читает сам движок; об этом говорим вслух, но только когда при
     *  себе был чужой голос — молчаливая подмена голоса слышна и без слов, а
     *  вот её причина незрячему не видна. */
    private fun applyEngineVoice(p: SpeechPlayer) {
        val cur = host.currentVoice()
        // Для реплик «голос, запомненный за движком» не годится: там одна
        // запись на всё, и подставлять чужой выбор книги нельзя.
        val saved = if (target == Target.REPLY) null else MainActivity.voiceForEngine(prefs, p.enginePackage)
        val v = p.voices.firstOrNull { it.name == cur }
            ?: p.voices.firstOrNull { it.name == saved }
        if (v != null) {
            if (v.name != cur) {
                p.selectVoice(v.name)
                host.voiceApplied(v, pickLang)
                // 29.11.2026: голос подобрали сами — всё равно даём услышать его
                // образцом, а не текущим предложением книги.
                if (target == Target.MAIN) playSample(v.name)
            }
            return
        }
        if (cur != null) host.toast(ctx.getString(R.string.voice_engine_reads_toast, cur))
    }

    private fun pickLangList() {
        host.withPlayer(R.string.voice_pick_lang) { p, temp ->
            waitVoices(p) { openLangList(p, temp) }
        }
    }

    /** Дождаться СПИСКА ГОЛОСОВ от движка, прежде чем решать, что показывать.
     *
     *  24.12.2026, пункт 21 отчёта по настройкам (20.12.2026): «строки
     *  „Язык: не выбран“ и „Голос: читает сам движок“ на нажатие список НЕ
     *  открывают, только всплывающая подсказка на секунду». Для незрячего это
     *  «нажал — ничего не произошло».
     *
     *  ПРИЧИНА: [SpeechPlayer.voices] — это СНИМОК, а не запрос (его заполняет
     *  [SpeechPlayer.refreshVoices] в стороне от главного потока). В Настройках
     *  без книги живого плеера нет: движок там поднимается прямо внутри
     *  `SettingsActivity.withVoiceEngine`, и ответ движка о голосах ещё не приехал
     *  к тому моменту, как диалог решает, что показывать. Пустой снимок читался как
     *  «голосов нет» — и человек получал тост вместо списка. Строки «Язык» и
     *  «Голос» при этом тоже врали: без плеера они показывают язык из настроек и
     *  «читает сам движок».
     *
     *  КАК ТЕПЕРЬ: снимок пуст — переспрашиваем движок ([askVoices], он же
     *  говорит «читаю список голосов…», если тот думает долго) и открываем список
     *  по факту. Тост остаётся только там, где он честен: движок и правда не отдал
     *  ни одного голоса. */
    private fun waitVoices(p: SpeechPlayer, attempt: Int = 0, then: () -> Unit) {
        if (p.voices.isNotEmpty() || attempt >= VOICE_WAIT_TRIES) {
            if (p.voices.isEmpty()) {
                Diag.log(
                    ctx, "tts",
                    "движок не отдал ни одного голоса за $attempt переспросов — говорю как есть"
                )
            }
            then()
            return
        }
        askVoices(p, announce = attempt == 0) {
            if (p.voices.isNotEmpty()) then()
            else main.postDelayed({ waitVoices(p, attempt + 1, then) }, 250)
        }
    }

    /** Список языков этого движка. Зовётся только после [waitVoices]. */
    private fun openLangList(p: SpeechPlayer, temp: Boolean) {
        val voices = p.voices
        if (voices.isEmpty()) {
            host.toast(ctx.getString(R.string.no_voices))
            if (temp) p.shutdown()
            return
        }
        val langs = VoicePick.langs(voices, pickLang)
        val labels = langs.map { VoicePick.langTitle(ctx, it.code, it.voices.size) }.toTypedArray()
        val idx = langs.indexOfFirst { it.code == pickLang }.coerceAtLeast(0)
        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.voice_pick_lang)
            .setSingleChoiceItems(labels, idx) { d, which ->
                d.dismiss()
                val code = langs[which].code
                pickLang = code
                // Язык выбран РУКАМИ: пока человек не сменит голос, строка
                // «Язык» держит именно этот язык (см. refresh).
                langPickedByUser = true
                host.langApplied(code)
                // 29.10.2026, жалоба Сержа: «выбрал русский язык, а голос
                // остался белорусский». Язык был ТОЛЬКО фильтром списка: голос
                // не менялся, звук оставался прежним, и строка «Голос» врала о
                // том, что слышно. Теперь язык — это и есть переключение:
                // ставим голос ВЫБРАННОГО языка (тот, что запомнен за
                // движком, если он этого языка, иначе первый).
                val pool = langs[which].voices
                val remembered = MainActivity.voiceForEngine(prefs, p.enginePackage)
                val pick = pool.firstOrNull { it.name == remembered } ?: pool.firstOrNull()
                if (pick != null) {
                    p.selectVoice(pick.name)
                    if (target == Target.MAIN) {
                        MainActivity.rememberVoiceForEngine(prefs, p.enginePackage, pick.name)
                    }
                    host.voiceApplied(pick, code)
                    // 29.11.2026: тот же образец после автоподбора по языку.
                    if (target == Target.MAIN) playSample(pick.name)
                }
                refresh()
                host.redraw()
            }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
        if (temp) dlg.setOnDismissListener { p.shutdown() }
    }

    private fun pickVoice() {
        host.withPlayer(R.string.voice_pick_voice) { p, temp ->
            waitVoices(p) { openVoiceList(p, temp) }
        }
    }

    /** Список голосов выбранного языка. Зовётся только после [waitVoices].
     *
     *  Если голосов этого языка у движка нет, а другие есть, открываем СПИСОК
     *  ЯЗЫКОВ, а не тост (24.12.2026, пункт 21 отчёта): выбор языка сам подбирает
     *  голос, поэтому человек одним касанием уходит туда, где голоса есть, вместо
     *  «нажал „Голос“ — и ничего не произошло». */
    private fun openVoiceList(p: SpeechPlayer, temp: Boolean) {
        val voices = p.voices
        if (voices.isEmpty()) {
            host.toast(ctx.getString(R.string.no_voices))
            if (temp) p.shutdown()
            return
        }
        // Список — только выбранного языка: чужие языки не подмешиваются.
        // Язык сверяем с голосами ЭТОГО плеера: в Настройках без книги он
        // поднимается только сейчас, и записанный язык мог движку не достаться.
        pickLang = VoicePick.pickLangFor(voices, pickLang, host.currentVoice())
        val list = VoicePick.voicesOf(voices, pickLang)
        if (list.isEmpty()) {
            Diag.log(
                ctx, "tts",
                "язык ${pickLang ?: "не выбран"} — голосов нет, а у движка их ${voices.size}: " +
                    "открываю список языков"
            )
            openLangList(p, temp)
            return
        }
        val labels = list.map { VoicePick.voiceLabel(it) }.toTypedArray()
        val idx = list.indexOfFirst { it.name == host.currentVoice() }
        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.voice_pick_voice)
            .setSingleChoiceItems(labels, idx) { _, which ->
                // Список остаётся открытым: голос подбирается на слух, и
                // закрывать окно после каждого касания — значит заново
                // открывать строку «Голос» и листать до того же места.
                // Закрывает список сам читатель, кнопкой «Закрыть».
                val v = list[which]
                // 29.10.2026, жалоба Сержа по скриншоту: «выбираю белорусский
                // голос, а в строке „Язык“ остаётся русский». Причина: язык
                // строки — это фильтр списка, и он не менялся при выборе
                // голоса, да ещё и уходил в настройки как язык выбранного
                // голоса. Теперь язык СЛЕДУЕТ за голосом: выбрал белорусский
                // голос — открытым языком и записанным языком становится
                // белорусский.
                val voiceLang = VoicePick.codeOf(v)
                pickLang = voiceLang
                // Голос важнее ручного выбора языка: язык теперь следует за ним.
                langPickedByUser = false
                p.selectVoice(v.name)
                // msg5726: голос помним за движком, которому он выбран, —
                // вернёшься на этот движок, и голос вернётся сам. Репликам
                // эта память не нужна: у них своя запись голоса.
                if (target == Target.MAIN) {
                    MainActivity.rememberVoiceForEngine(prefs, p.enginePackage, v.name)
                }
                host.voiceApplied(v, voiceLang)
                refresh()
                host.redraw()
                // 29.11.2026 (просьба Сержа): «когда выбираю голос, он читает
                // текущее предложение, пускай читает образец». Поэтому образец
                // звучит ВСЕГДА, а не только в Настройках, где книги нет:
                // перечитки текущей фразы книги больше нет (см.
                // MainActivity.voiceApplied). Книга при этом ставится на паузу
                // внутри [playSample], чтобы два голоса не звучали разом.
                if (target == Target.MAIN) playSample(v.name)
            }
            .setNegativeButton(R.string.toc_close, null)
            .create()
        dlg.show()
        // 29.10.2026, просьба Сержа: закрыли список голосов — образец
        // обрывается. Прежде он договаривал и звучал уже в книге, куда человек
        // уходил из этого окна.
        dlg.setOnDismissListener {
            stopSample()
            if (temp) p.shutdown()
        }
    }

    // ---------------- Способ чтения и пауза (29.10.2026) ----------------

    /** Выбор способа чтения для пары «движок + голос» ([ReadWay]).
     *
     *  Два положения и ни одного лишнего: «голосом движка» (по умолчанию — так
     *  читает и @Voice) и «файлами». Положение «решает читалка» убрано 29.10.2026
     *  по просьбе Сержа: «может, вообще убрать автоматический режим — оставить
     *  только по умолчанию и файлами». Оно и было тем самым «то работает, то
     *  нет»; теперь способ железный, а ошибиться может только человек — и он же
     *  это исправит одним касанием.
     *
     *  Выбор уходит в хост сразу: в читалке он применяется к живой книге (текущая
     *  фраза перечитывается новым способом), в Настройках — к живому плееру, если
     *  книга открыта. Длинного пояснения в окне нет: в одном окне со списком оно
     *  уже отнимало место у списка (17.10.2026). */
    private fun pickReadWay() {
        val values = intArrayOf(ReadWay.DIRECT, ReadWay.FILE)
        val labels = values.map { ReadWay.label(it) }.toTypedArray()
        val cur = values.indexOf(host.readWay()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.read_way_row)
            .setSingleChoiceItems(labels, cur) { d, which ->
                val way = values[which]
                host.readWayChanged(way)
                d.dismiss()
                refresh()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Сколько тишины движка оставлять на стыке фраз (мс). Значение общее с
     *  Настройками — [MainActivity.KEY_PAUSE_KEEP]. */
    private fun pauseKeep(): Int =
        prefs.getInt(MainActivity.KEY_PAUSE_KEEP, MainActivity.PAUSE_KEEP_DEFAULT)

    private fun pauseKeepLabel(): String = when (pauseKeep()) {
        0 -> ctx.getString(R.string.pause_keep_0)
        300 -> ctx.getString(R.string.pause_keep_300)
        600 -> ctx.getString(R.string.pause_keep_600)
        else -> ctx.getString(R.string.pause_keep_130)
    }

    /** «Пауза между предложениями» — только для файлового способа: при чтении
     *  голосом движка паузы ставит сам движок. */
    private fun pickPauseKeep() {
        val values = intArrayOf(0, 130, 300, 600)
        val labels = arrayOf(
            R.string.pause_keep_0, R.string.pause_keep_130,
            R.string.pause_keep_300, R.string.pause_keep_600,
        ).map { ctx.getString(it) }.toTypedArray()
        val cur = values.indexOf(pauseKeep()).let { if (it < 0) 1 else it }
        MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.pause_keep_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                val ms = values[which]
                prefs.edit { putInt(MainActivity.KEY_PAUSE_KEEP, ms) }
                host.pauseKeepChanged(ms)
                d.dismiss()
                refresh()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    // ---------------- Строки ----------------
    /** Строка-значение: объявлена обычным текстом (TalkBack не говорит «кнопка»),
     *  как все выбиралки Настроек — сортировка, папка, таймер. */
    private fun valueRow(): Button = Button(ctx).apply {
        textSize = 16f
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12f), 0, dp(12f), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(2f)
            bottomMargin = dp(2f)
        }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.TextView"
            }
        }
    }

    /** Строка словаря — держим её у себя: состояние меняется в отдельном окне, и
     *  после возврата строку надо переписать ([refresh]), иначе она продолжает
     *  говорить «выключен», когда словарь уже включён (жалоба Сержа 27.09.2026). */
    private var dictRowView: Button? = null

    /** Строка «Словарь произношения» — ОДНА И ТА ЖЕ и в Настройках, и в панели
     *  голоса из книги (просьба Сержа 27.09.2026: «мы же договорились, что
     *  параметры голоса одинаковые и из настроек, и из кнопки голоса»). Стоит
     *  внизу, после ползунков: и там, и тут её ставит хост, потому что ползунки
     *  рисует он. */
    fun dictRow(): Button = valueRow().apply {
        text = withHintText(ctx.getString(R.string.dict_row), dictValue())
        setOnClickListener {
            val i = android.content.Intent(ctx, DictActivity::class.java)
            if (ctx !is android.app.Activity) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        }
        dictRowView = this
    }

    /** Состояние словаря словами: выключен или сколько в нём правил. */
    private fun dictValue(): String =
        if (!Dict.enabled(ctx)) ctx.getString(R.string.dict_row_off)
        else ctx.getString(R.string.dict_row_on, Dict.load(ctx).size)

    /** Название строки и приглушённое пояснение второй строкой — как у строк
     *  подразделов Настроек. */
    private fun withHintText(title: String, hint: String): CharSequence =
        android.text.SpannableStringBuilder().apply {
            append(title)
            append("\n")
            val start = length
            append(hint)
            setSpan(
                android.text.style.RelativeSizeSpan(0.76f),
                start, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                android.text.style.ForegroundColorSpan(Palette.DIM),
                start, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

    /** Первая строка набора — действие, поэтому настоящая кнопка: слово
     *  «кнопка» здесь уместно и отличает её от строк-значений.
     *
     *  29.11.2026 (просьба Сержа): в этой строке ТОЛЬКО проба голоса, во всех
     *  трёх местах, где набор живёт (читалка, Настройки, окно реплик). Кнопку
     *  «Читать» он попросил убрать: «в диалоге выбора голоса „Читать“ запускает
     *  чтение всего текста, а не маленький тестовый кусок», и на экране это
     *  выглядело как два одинаковых действия. Чтение и пауза книги есть на самом
     *  экране читалки, дублировать их здесь незачем.
     *
     *  Работа строки: в читалке и Настройках — образец отдельным плеером
     *  ([playSample]), в окне реплик — образец репликовым голосом через хост
     *  (свой экземпляр, чтобы не перебить книгу). */
    private fun actionRow(): Button = Button(ctx).apply {
        textSize = 16f
        isAllCaps = false
        text = ctx.getString(R.string.voice_preview_row)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12f), 0, dp(12f), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(2f)
            bottomMargin = dp(6f)
        }
        setOnClickListener {
            // 29.11.2026: книга больше НЕ читается этой строкой. В читалке и
            // Настройках образец говорит отдельный плеер, в окне реплик —
            // репликовый голос через хост (свой экземпляр, чтобы не перебить
            // чтение книги).
            if (target == Target.REPLY) host.togglePlay() else playSample()
        }
    }

    // ---------------- Образец фразы (книги нет) ----------------

    /** Плеер образца живёт в [SampleVoice] (29.10.2026): его гасит и закрытие
     *  списка голосов, и начало чтения книги из другого окна. Здесь — только
     *  «пусть звучит». */
    private val main = Handler(Looper.getMainLooper())

    fun playSample(voiceName: String? = null, engineName: String? = host.currentEngine()) {
        // Два голоса разом звучать не должны: читалка точно молчит (книгу ставим
        // на паузу), но движок мог остаться в чужом окне.
        ReaderEngine.pausePlayback()
        val p = SampleVoice.take(ctx)
        // 07.12.2026, жалоба Сержа «выбрал такой движок, а читает предыдущий»,
        // журнал 02:10: образец брал движок ИЗ НАСТРОЕК, а в панели читалки выбор
        // пишется в настройки только при её закрытии. Поэтому после смены движка
        // образец звучал прежним движком и прежним голосом (в журнале
        // «переключаю движок: системный → ru.kost.ruvoice» сразу после того, как
        // набор применил TeraTTS). Теперь движок образца — тот, что выбран в
        // наборе сейчас; null значит «системный».
        val want = engineName
        if (p.isReady && p.enginePackage == want) {
            speakWithVoiceList(p, voiceName)
            return
        }
        p.setEngine(want) { ok ->
            main.post {
                if (ok) speakWithVoiceList(p, voiceName)
                else host.toast(ctx.getString(R.string.voice_preview_failed))
            }
        }
    }

    /** Сказать образец, но сперва дождаться СПИСКА ГОЛОСОВ НЫНЕШНЕГО движка.
     *
     *  Почему ждать. Сразу после [SpeechPlayer.setEngine] список голосов ещё от
     *  прежнего движка, и [SpeechPlayer.applySpeedAndVoice] по своему же правилу
     *  («список не пришёл — голос не трогаю») выбранный голос не ставит. Образец
     *  тогда звучал голосом движка по умолчанию — для человека это опять
     *  «выбрал один голос, а слышу другой». Ждём не дольше четырёх секунд:
     *  движок, который список не отдаёт, всё равно должен сказать образец. */
    private fun speakWithVoiceList(p: SpeechPlayer, voiceName: String?) {
        if (p.voicesFresh) {
            speakSample(p, voiceName)
            return
        }
        var spoken = false
        val go = {
            if (!spoken) {
                spoken = true
                speakSample(p, voiceName)
            }
        }
        Diag.log(
            ctx, "tts",
            "образец: жду список голосов движка ${p.enginePackage ?: "системный"}"
        )
        p.refreshVoices { main.post { go() } }
        main.postDelayed({ go() }, 4000)
    }

    private fun speakSample(p: SpeechPlayer, voiceName: String? = null) {
        p.stop()
        p.speed = prefs.getFloat(MainActivity.KEY_SPEED, 1f)
        p.pitch = prefs.getFloat(MainActivity.KEY_PITCH, 1f)
        p.volume = prefs.getFloat(MainActivity.KEY_VOLUME, 1f)
        // 29.11.2026: голос называет тот, кто его только что выбрал. Через настройки
        // он ещё не сохранён (панель пишет их при закрытии), и образец звучал бы
        // ПРЕЖНИМ голосом — то есть ровно то, на что жаловался Серж.
        val name = voiceName ?: prefs.getString(MainActivity.KEY_VOICE, null)
        name?.let { p.selectVoice(it) }
        // 07.12.2026: одной строкой видно, ЧЕМ звучит образец. По ней разбирается
        // жалоба «выбрал один движок, а слышу прежний»: движок и голос образца
        // должны совпадать с теми, что стоят в наборе.
        Diag.log(
            ctx, "tts",
            "образец: движок ${p.enginePackage ?: "системный"}, прошу голос ${name ?: "движковый"}"
        )
        // 19.10.2026, разбор журнала тестера («голоса не переключаются»):
        // образец фразы — всегда ОДИН И ТОТ ЖЕ текст, а кэш сыгранных ищет звук
        // по тексту. Поэтому после смены голоса играл файл ПРЕЖНЕГО голоса:
        // в журнале подряд «применил … DariyaNeural» и «играю из кэша сыгранных
        // (s_0.wav, 77952 байт)» — тот же файл, что звучал прошлым голосом.
        // Чистим перед образцом всегда: он и существует затем, чтобы услышать
        // ВЫБРАННЫЙ голос.
        p.dropPrepared()
        p.speak(ctx.getString(R.string.voice_preview_sample))
    }

    /** Погасить плеер образца (уход из Настроек). */
    fun shutdownSample() {
        SampleVoice.shutdown()
    }

    /** Оборвать образец, не гася движок: список голосов закрыли. */
    private fun stopSample() {
        SampleVoice.stop()
    }

    /** Подпись приложения-движка по пакету: движок ради подписи поднимать не надо. */
    private fun appLabel(pkg: String): String? = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: pkg

    private fun dp(v: Float): Int = (v * ctx.resources.displayMetrics.density).toInt()
}
