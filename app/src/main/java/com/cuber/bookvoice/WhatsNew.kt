package com.cuber.bookvoice

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat

/**
 * Окно «Что нового» после обновления (#18, msg4113-4141).
 *
 *  Зачем. Человек обновился — и не знает, что изменилось: читалку он глазами не
 *  просматривает, а новое чаще всего спрятано в жестах и формулировках. Окошко
 *  на полке называет 3-4 изменения фразами (их читают вслух) и уходит.
 *
 *  Когда показывается (условия согласованы, msg4125):
 *  1. только на полке и только в запуск — первый показ полки в этом окне;
 *  2. перед авто-открытием последней книги (вариант A): книга ждёт «Понятно»;
 *  3. если книга всё-таки успела открыться — окошко не показываем И НЕ помечаем
 *     показанным, оно доедет до следующего запуска.
 *
 *  Как отличаем обновление от первого запуска: `whats_new_seen_code` в prefs
 *  хранит versionCode, на котором человек видел окошко. Запись меньше текущего
 *  кода — обновились: показываем ВСЕ выпуски новее виденного (человек мог
 *  пропустить несколько). Равна — молчим. Больше (откатились на старую версию) —
 *  молча перезаписываем. Совсем нет записи — обновились с выпуска, где засечки
 *  ещё не было (0.4.25 и раньше): это обновление, показываем. А «самая первая
 *  установка» ловится отдельно и раньше — [markFirstRunIfFresh], из
 *  Application.onCreate: если у человека не осталось ни одного следа работы
 *  приложения, обновляться ему не с чего и окошко показывать не за что.
 *
 *  Тексты — строки в ресурсах `whats_new_<versionCode>`, по одной на пункт
 *  (см. whats_new_strings.xml). Новый выпуск с новостями = поднять versionCode
 *  в build.gradle.kts и дописать строки сюда, в [NOTES]. Ключ именно код, а не
 *  имя версии: имя меняется от рекламных соображений, код — никогда.
 *
 *  Переслушать список можно из «О программе» (msg4133): с одной кнопкой в
 *  окошке текст иначе пропадал бы навсегда.
 */
object WhatsNew {

    private const val PREFS = "reader"
    private const val KEY_SEEN = "whats_new_seen_code"

    /** 24.10.2026: подпись увиденного — «код выпуска: число пунктов». Зачем: в
     *  пробах versionCode не меняется, и добавленные в том же выпуске пункты
     *  иначе не показались бы никому, кроме тех, кто ставит новую версию. Теперь
     *  окно выходит и на пробе — ровно один раз на НОВЫЙ набор пунктов, а не на
     *  каждую сборку (иначе тестер получал бы его поверх каждого прогона). */
    private const val KEY_SEEN_SIG = "whats_new_seen_sig"

    /** Новости по выпускам: versionCode → пункты (строковые ресурсы). Порядок
     *  вставки — порядок показа. Выпуск без записи здесь просто молчит. */
    private val NOTES: Map<Int, List<Int>> = linkedMapOf(
        102 to listOf(
            R.string.whats_new_102_1,
            R.string.whats_new_102_2,
            R.string.whats_new_102_3,
            R.string.whats_new_102_4,
            R.string.whats_new_102_5,
            R.string.whats_new_102_6,
            R.string.whats_new_102_7,
            R.string.whats_new_102_8,
            R.string.whats_new_102_9,
            R.string.whats_new_102_10,
        ),
        // 0.4.56: блок 103 убран целиком — 0.4.43 публичным релизом не вышла,
        // а её пункт про «Останавливать чтение» объявлял удалённую настройку.
        // Всё накопленное с 0.4.42 идёт одним блоком, тексты утверждены
        // Сергеем (msg6455, «да нормально так» msg6457).
        116 to listOf(
            R.string.whats_new_116_1,
            R.string.whats_new_116_2,
            R.string.whats_new_116_3,
            R.string.whats_new_116_4,
            R.string.whats_new_116_5,
            R.string.whats_new_116_6,
            R.string.whats_new_116_7,
            R.string.whats_new_116_8,
        ),
        // 0.4.67: правило «только крупное» здесь сознательно нарушено по просьбе
        // Сергея (23.09.2026): «по одной строчке буквально про каждое изменение,
        // чтобы тестеры поняли, что изменилось». Выпуск почти целиком про сроки
        // ожидания и очередь фраз — то есть ровно про то, что человек слышит как
        // заминку и паузы, и молчать об этом в окне новостей было бы странно.
        127 to listOf(
            R.string.whats_new_127_1,
            R.string.whats_new_127_2,
            R.string.whats_new_127_3,
            R.string.whats_new_127_4,
            R.string.whats_new_127_5,
            R.string.whats_new_127_6,
            R.string.whats_new_127_7,
        ),
        // 0.4.68: тот же порядок — по строке на изменение (просьба Сергея
        // 24.09.2026 остаётся в силе: тестеры должны понимать, что поменялось).
        // Здесь всё про задержку перед звуком и про темп — то, что слышно с
        // первого нажатия.
        128 to listOf(
            R.string.whats_new_128_1,
            R.string.whats_new_128_2,
            R.string.whats_new_128_3,
            R.string.whats_new_128_4,
        ),
        // 0.4.69: по строке на изменение (вопрос Сергея 24.09.2026: «говорит,
        // что скачивает FB2, а скачивает в zip»).
        129 to listOf(
            R.string.whats_new_129_1,
            R.string.whats_new_129_2,
            R.string.whats_new_129_3,
        ),
        // 0.4.70: по строке на изменение (архив «Жизнь в поместье» от Сергея
        // 24.09.2026 — внутри книга в PDF и служебный файл описания).
        130 to listOf(
            R.string.whats_new_130_1,
            R.string.whats_new_130_2,
        ),
        // 0.4.71: по строке на изменение (книга «Жизнь в поместье»: чистка
        // колонтитулов, номеров и буквиц в текстовом слое скана).
        131 to listOf(
            R.string.whats_new_131_1,
            R.string.whats_new_131_2,
            R.string.whats_new_131_3,
        ),
        // 0.4.72: доводка чистки скана по учебнику «Человек и мир. 2 класс».
        132 to listOf(
            R.string.whats_new_132_1,
            R.string.whats_new_132_2,
            R.string.whats_new_132_3,
        ),
        // 0.4.73: переход по главам отменялся чужой целью прокрутки.
        133 to listOf(
            R.string.whats_new_133_1,
            R.string.whats_new_133_2,
        ),
        // 0.4.74: шаги по книге на паузе начинают читать (просьба Сергея).
        134 to listOf(
            R.string.whats_new_134_1,
            R.string.whats_new_134_2,
        ),
        // 0.4.76: переключение синтезатора откатывалось на системный движок.
        136 to listOf(
            R.string.whats_new_136_1,
        ),
        // 0.4.77: «волшебное касание» TalkBack снова ставит паузу.
        137 to listOf(
            R.string.whats_new_137_1,
        ),
        // 0.4.79: лента списка, разошедшаяся с книгой, пересобирается сама.
        139 to listOf(
            R.string.whats_new_139_1,
        ),
        // 0.4.80: кэш текста не теряет признак «название придумали мы».
        140 to listOf(
            R.string.whats_new_140_1,
        ),
        // 0.4.81: настоящая причина рассинхрона — ошибка поиска строки ленты.
        141 to listOf(
            R.string.whats_new_141_1,
        ),
        // 0.4.82: вторая причина «переключается на системный» — гасили движок
        // во время его запуска.
        142 to listOf(
            R.string.whats_new_142_1,
        ),
        // 0.4.87: сводный блок вместо 143, 144 и 146 — те выпуски публичным
        // релизом не выходили, тестеры оставались на 0.4.82 (142). По просьбе
        // Сергея 26.09.2026 в окне оставлено только самое основное: строка про
        // исправления и три вещи, которые видно сразу, — фоновая загрузка,
        // действия строки в меню TalkBack, пункт «Действия», и порядок в
        // синхронизации. Блоки 143,
        // 144 и 146 убраны целиком, как когда-то блок 103. Поводом для 0.4.87
        // был журнал 25.09.2026: заливка двенадцати мегабайт каждые
        // тринадцать секунд.
        147 to listOf(
            R.string.whats_new_147_1,
            R.string.whats_new_147_2,
            R.string.whats_new_147_3,
            R.string.whats_new_147_4,
        ),
        // 0.5.x (versionCode 234): сводный блок всего крупного с прошлого
        // публичного релиза 0.4.87 (147). Блоки 148-165 были детальными — по
        // строке на изменение; для релиза их заменили этим списком, чтобы окно
        // показывало только крупное, без мелочей (просьба Сержа 03.10.2026).
        234 to listOf(
            R.string.whats_new_234_1,
            R.string.whats_new_234_2,
            R.string.whats_new_234_3,
            R.string.whats_new_234_4,
            R.string.whats_new_234_5,
            R.string.whats_new_234_6,
        ),
        // 24.10.2026: способы чтения поменялись местами — обычное чтение теперь
        // голосом движка, как у обычных читалок. Просьба Сержа: показать РОВНО
        // ДВА пункта про это и больше ничего («две строки, больше ничего не надо»).
        // Прежний сводный блок 0.7.0 (восемь пунктов про разбор книг, PDF и
        // оглавление) из окна убран по той же просьбе.
        // Ключ 253 стоит ниже ключа 234 нарочно: те, кто обновляется с 0.6.0,
        // увидят ровно эти две строки. Для проб versionCode не меняется, поэтому
        // тот же набор продублирован и здесь — иначе окно тестерам не вышло бы
        // вовсе (подпись набора считается по числу пунктов, см. [sig]).
        253 to listOf(
            R.string.whats_new_254_1,
            R.string.whats_new_254_2,
        ),
        // Тот же текст на выпуск 254: его увидят те, кто обновится уже с 0.7.0.
        // 04.11.2026: 254 — это выпуск 0.8.0. Прежние две строки про способ
        // чтения здесь больше не нужны (их видели обновлявшиеся с 0.6.0), теперь
        // набор = шесть пунктов выпуска, согласованных Сержем («да нормально»).
        254 to listOf(
            R.string.whats_new_0_8_1,
            R.string.whats_new_0_8_2,
            R.string.whats_new_0_8_3,
            R.string.whats_new_0_8_4,
            R.string.whats_new_0_8_5,
            R.string.whats_new_0_8_6,
        ),
        // 0.9.0: выпуск 258 — пачки из каталога, файловый менеджер, autofilter
        // мёртвых записей, честный синтезатор, папки для сканa. Тексты утвердил
        // Серж 23.11.2026.
        258 to listOf(
            R.string.whats_new_258_1,
            R.string.whats_new_258_2,
            R.string.whats_new_258_3,
            R.string.whats_new_258_4,
            R.string.whats_new_258_5,
        ),
        // 0.9.1: выпуск 259 (09.12.2026) — обрывы чтения, голоса и образец,
        // синхронизация «книга = имя+размер», строка места и оглавление с
        // процентами, проверка подписи обновления, секреты вне копий.
        259 to listOf(
            R.string.whats_new_259_1,
            R.string.whats_new_259_2,
            R.string.whats_new_259_3,
            R.string.whats_new_259_4,
            R.string.whats_new_259_5,
        ),
        // 0.9.2 (13.12.2026): обход диктором по элементам, архивы из каталогов,
        // нечитаемые форматы, дубли серий, обложка в режиме без текста и одна
        // дверь к словарю.
        260 to listOf(
            R.string.whats_new_260_1,
            R.string.whats_new_260_2,
            R.string.whats_new_260_3,
            R.string.whats_new_260_4,
            R.string.whats_new_260_5,
            R.string.whats_new_260_6,
        ),
        // 0.9.3 (17.12.2026): серии на полке — сворачиваемые группы, режим «только
        // серии» и сортировка «серии наверху», докачка недостающих с ленты серии,
        // память убранного и предложение следующей книги серии в конце чтения.
        261 to listOf(
            R.string.whats_new_261_1,
            R.string.whats_new_261_2,
            R.string.whats_new_261_3,
            R.string.whats_new_261_4,
            R.string.whats_new_261_5,
            R.string.whats_new_261_6,
        ),
        262 to listOf(
            R.string.whats_new_262_1,
            R.string.whats_new_262_2,
            R.string.whats_new_262_3,
            R.string.whats_new_262_4,
        ),
        263 to listOf(
            R.string.whats_new_263_1,
            R.string.whats_new_263_2,
            R.string.whats_new_263_3,
        ),
        264 to listOf(
            R.string.whats_new_264_1,
            R.string.whats_new_264_2,
            R.string.whats_new_264_3,
        ),
        265 to listOf(
            R.string.whats_new_265_1,
            R.string.whats_new_265_2,
            R.string.whats_new_265_3,
        ),
        // 0.9.8 (20.12.2026): падение раздела «Библиотека и скачанные» из-за
        // `%1 запись` в plurals — жило с 0.9.3 и отнимало настройки у всякого, кто
        // убирал книги с полки. Плюс общий склонитель, который не роняет экран.
        266 to listOf(
            R.string.whats_new_266_1,
            R.string.whats_new_266_2,
            R.string.whats_new_266_3,
            R.string.whats_new_266_4,
            R.string.whats_new_266_5,
        ),
        // 0.9.9 (24.12.2026): настройки, которые Серж слышал, но не просил трогать,
        // пока сам не решил. Мёртвые строки «Язык» и «Голос» (пустой снимок голосов
        // вместо ожидания), «выбрано», вшитое в пункт списка, значки в читаемых
        // названиях и окно «Папки для сканирования» без кнопки «Закрыть».
        267 to listOf(
            R.string.whats_new_267_1,
            R.string.whats_new_267_2,
            R.string.whats_new_267_3,
            R.string.whats_new_267_4,
        ),
        // 0.9.10 (24.12.2026): своя синхронизация по WebDAV — третья дверь наружу
        // после Яндекса и Google, для тех, кто поднимает NextCloud у себя. Плюс
        // разобранная простыня «Что нового» (по окну на выпуск, правка 3bb1b7c
        // лежала в репозитории с ночи и уехала первым же выпуском).
        268 to listOf(
            R.string.whats_new_268_1,
            R.string.whats_new_268_2,
            R.string.whats_new_268_3,
            R.string.whats_new_268_4,
            R.string.whats_new_268_5,
        ),
    )

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun currentCode(c: Context): Int = runCatching {
        val pi = c.packageManager.getPackageInfo(c.packageName, 0)
        PackageInfoCompat.getLongVersionCode(pi).toInt()
    }.getOrDefault(0)

    /** Заведены ли новости для этой версии — по этому признаку вход «Что нового»
     *  появляется в «О программе». */
    fun hasNotes(c: Context): Boolean = !NOTES[currentCode(c)].isNullOrEmpty()

    /**
     * Первый запуск ПОСЛЕ УСТАНОВКИ: засечки нет и других следов работы
     * приложения в prefs тоже нет. Зовётся из Application.onCreate — раньше
     * любого экрана, поэтому «prefs пуст» честно значит «человек только что
     * поставил BookVoice и ещё ничего не делал». Такому окошко не нужно:
     * обновляться ему не с чего. Запоминаем версию и молчим — до следующего
     * обновления.
     */
    fun markFirstRunIfFresh(c: Context) {
        val p = prefs(c)
        if (p.contains(KEY_SEEN)) return
        if (p.all.isNotEmpty()) return // приложение уже работало — это обновление
        val code = currentCode(c)
        p.edit { putInt(KEY_SEEN, code).putString(KEY_SEEN_SIG, sig(c, code)) }
        Diag.log(c, "whatsnew", "первый запуск после установки: запомнил версию $code")
    }

    /** Подпись «этот набор пунктов уже видели»: код выпуска + число пунктов.
     *  Так окно выходит один раз на НОВЫЙ набор, даже если versionCode не менялся
     *  (пробы), и не выходит повторно на том же. */
    private fun sig(c: Context, code: Int): String = "$code:${NOTES[code]?.size ?: 0}"

    /** Выпуски новее [seen] и не новее [cur], от свежего к старому — каждый своими
     *  пунктами, НЕ слитые в один список.
     *
     *  24.12.2026, просьба Сержа («сделай, чтобы не была такая длинная простыня»):
     *  окно собирало пункты ВСЕХ пропущенных выпусков. Тот, кто обновился с 0.9.2
     *  через пять выпусков, получал один узел на 28 пунктов — диктор читает это
     *  десять минут, а человек к тому времени уже не помнит, начало чего слушает.
     *  Теперь показ идёт по одному выпуску за окно, а дальше — по кнопке. */
    private fun groupsBetween(seen: Int, cur: Int): List<List<Int>> =
        NOTES.filterKeys { it > seen && it <= cur }
            .toList()
            .sortedByDescending { it.first }
            .map { it.second }
            .filter { it.isNotEmpty() }

    /** Выдача результата ровно один раз на всю цепочку окон. Нужно потому, что
     *  полка по этому вызову открывает последнюю книгу: дважды открыть нельзя, а
     *  окно между выпусками закрывается и тут же открывается следующее. */
    private class Gate {
        var closed: ((Boolean) -> Unit)? = null
        private var fired = false

        fun finish(proceed: Boolean) {
            if (fired) return
            fired = true
            closed?.invoke(proceed)
        }
    }

    /**
     * Показать окошко на полке при запуске. Возвращает true, если окошко развернулось:
     * тогда [onClosed] позовут по его закрытию и скажут, продолжать ли запуск —
     * `false` приходит, когда человек ушёл по кнопке в Telegram (открывать книгу
     * вдогонку нельзя: чтение зазвучало бы за спиной, в чужом приложении; вернётся
     * на полку — запуск откроет книгу как обычно).
     */
    fun showOnLaunch(act: Activity, onClosed: (Boolean) -> Unit): Boolean {
        val cur = currentCode(act)
        val seen = prefs(act).getInt(KEY_SEEN, 0)
        // 24.10.2026: подпись набора пунктов. Код версии у проб не меняется, и без
        // подписи добавленные в том же выпуске пункты не показались бы никому
        // (просьба Сержа: «чтобы тестеры прочитали и поняли, что происходит»).
        val sig = sig(act, cur)
        val seenSig = prefs(act).getString(KEY_SEEN_SIG, null)
        if (cur == seen && seenSig == sig) return false
        if (cur < seen) {
            // Откат на более старую версию: молча перезаписываем, иначе после
            // возврата на новую окошко показалось бы второй раз.
            prefs(act).edit { putInt(KEY_SEEN, cur).putString(KEY_SEEN_SIG, sig) }
            Diag.log(act, "whatsnew", "версия старше виденной ($cur < $seen) — молча перезаписал")
            return false
        }
        // seen == 0 — обновились с выпуска, где засечки не было (до 0.4.26).
        // Свежая установка сюда не доходит: её отметил markFirstRunIfFresh.
        // Условие 3 (msg4125): книга успела открыться первой — окошко не
        // показываем И НЕ помечаем показанным: доедет до следующего запуска.
        if (MainActivity.active != null) {
            Diag.log(act, "whatsnew", "книга уже открыта — окошко не показываю и не помечаю")
            return false
        }
        // Обычное обновление — выпуски после виденного, но в окно идёт только
        // САМЫЙ СВЕЖИЙ, а прошлые добираются по кнопке «Что было раньше»
        // (24.12.2026, просьба Сержа — против простыни). Тот же код версии, но
        // ДРУГОЙ набор пунктов (проба с новыми строками) — показываем набор текущего
        // выпуска целиком: человек должен прочитать, что произошло.
        var groups = groupsBetween(seen, cur)
        if (groups.isEmpty()) {
            NOTES[cur]?.takeIf { it.isNotEmpty() }?.let { groups = listOf(it) }
        }
        if (groups.isEmpty()) {
            // Выпуск без новостей — отмечаем, чтобы не проверять его каждый запуск.
            prefs(act).edit { putInt(KEY_SEEN, cur).putString(KEY_SEEN_SIG, sig) }
            Diag.log(act, "whatsnew", "новостей на $cur нет — просто отметил")
            return false
        }
        if (act.isFinishing || act.isDestroyed) return false
        // Помечаем ДО показа: окошко одноразовое, а показанное дважды хуже
        // пропущенного (человек не поймёт, почему оно вернулось).
        prefs(act).edit { putInt(KEY_SEEN, cur).putString(KEY_SEEN_SIG, sig) }
        Diag.log(
            act, "whatsnew",
            "показываю «Что нового» ($seen → $cur, подпись $sig): выпусков ${groups.size}, " +
                "пунктов всего ${groups.sumOf { it.size }}, в первом окне ${groups.first().size}"
        )
        showGroups(act, groups, 0, Gate().apply { closed = onClosed })
        return true
    }

    /** Переслушать новости текущей версии — вход из «О программе» (msg4133).
     *  Только текущего выпуска: история к этому входу отношения не имеет. */
    fun showForAbout(act: Activity) {
        val res = NOTES[currentCode(act)]?.takeIf { it.isNotEmpty() } ?: return
        showGroups(act, listOf(res), 0, Gate())
    }

    /** Одно окно = один выпуск. Кнопка «Что было раньше» ведёт к предыдущему
     *  выпуску и так до самого старого: вместо двадцати восьми пунктов одной
     *  строкой человек слушает короткое окно и сам решает, копать ли дальше.
     *  Результат цепочки отдаётся через [Gate] ровно один раз — иначе полка
     *  открыла бы последнюю книгу несколько раз. */
    private fun showGroups(act: Activity, groups: List<List<Int>>, index: Int, gate: Gate) {
        if (index >= groups.size) return
        if (act.isFinishing || act.isDestroyed) {
            // Показывать некому: сообщаем, что человек ушёл, чтобы полка не ждала.
            gate.finish(false)
            return
        }
        show(
            act,
            groups[index].map { act.getString(it) },
            if (index + 1 < groups.size) act.getString(R.string.whats_new_older) else null,
            onOlder = { showGroups(act, groups, index + 1, gate) },
            onDismiss = { gate.finish(it) },
        )
    }

    private fun show(
        act: Activity,
        notes: List<String>,
        olderLabel: String?,
        onOlder: () -> Unit,
        onDismiss: (proceed: Boolean) -> Unit,
    ) {
        if (act.isFinishing || act.isDestroyed) return
        var wentToGroup = false
        var wantedOlder = false
        val builder = MaterialAlertDialogBuilder(act)
            .setTitle(act.getString(R.string.whats_new_title))
            // Пункты разделяем пустой строкой: скринридер делает паузу, глаз
            // видит отдельные строки. Одна простыня читается и звучит хуже.
            .setMessage(notes.joinToString("\n\n"))
            .setPositiveButton(act.getString(R.string.whats_new_ok), null)
            .setNeutralButton(act.getString(R.string.whats_new_group)) { _, _ ->
                wentToGroup = true
                AuthorContact.open(act)
            }
        if (olderLabel != null) {
            builder.setNegativeButton(olderLabel) { _, _ ->
                // Флаг ставим ДО закрытия окна: это не выход человека, а переход
                // к следующему выпуску, отдавать результат ещё рано.
                wantedOlder = true
                onOlder()
            }
        }
        val dlg = builder.create()
        // Закрытие — любое: кнопкой, «назад» или уходом в Telegram. Запуск
        // продолжается только если человек остался в приложении.
        dlg.setOnDismissListener { if (!wantedOlder) onDismiss(!wentToGroup) }
        dlg.show()
    }
}
