package com.cuber.bookvoice

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Слежение за тем, КУДА идёт звук чтения (#99; переписано 18.12.2026 после жалобы
 * двух тестеров).
 *
 * Жалоба по словам Сержа: «с bluetooth-наушниками чтение встаёт на паузу, а когда
 * подключит колонку или другие наушники — на паузу НЕ становится: снимаешь
 * устройство, а книга читается в пустоту». Второй тестер то же самое про часть
 * своих bluetooth-устройств.
 *
 * ПОЧЕМУ ТАК БЫЛО. Раньше правдой считался единственный сигнал —
 * [AudioManager.ACTION_AUDIO_BECOMING_NOISY]. В справочнике он назван «a hint» и
 * описан так: шлётся, когда проводная гарнитура вынута ИЛИ A2DP-приёмник отключился
 * И система СОБРАЛАСЬ перевести маршрут на динамик телефона
 * (https://developer.android.com/reference/android/media/AudioManager#ACTION_AUDIO_BECOMING_NOISY).
 * Из этих трёх «и» получаются четыре случая, когда слушатель молчит, а звук уже
 * не там:
 *  1) система не сочла наше воспроизведение «игрой на этом устройстве»: звук
 *     произносит ЧУЖОЕ приложение (движок синтеза речи), а не мы;
 *  2) маршрут ушёл не на динамик, а в другое внешнее устройство (вторые наушники,
 *     колонка, переезд A2DP→SCO) — «шумно» не стало, уведомления нет;
 *  3) устройство выключили, а стек связи ещё не заметил: адрес висит подключённым
 *     до таймаута наблюдения, ни одного события нет вовсе;
 *  4) прошивочные особенности вендоров — на части сборок уведомление приходит не
 *     для всех профилей (у гарнитуры приходит, у колонки нет — ровно то, что
 *     рассказали тестеры).
 *
 * ВТОРАЯ ПРИЧИНА — НАША СОБСТВЕННАЯ, и она хуже. Слушатель вешался в onStart окна
 * читалки и снимался в onStop. А чтение без окна (экран погас, вышли из читалки,
 * книга продолжает читать — см. [ReaderEngine.windowGoneWhilePlaying]) — штатный
 * режим, им пользуются постоянно. Значит стоило закрыть окно, как пауза при
 * отключении наушников переставала работать ВООБЩЕ, при любом устройстве.
 *
 * КАК ТЕПЕРЬ. Два независимых сигнала, живой пока идёт чтение, а не пока окно на
 * экране:
 *  1) [AudioManager.ACTION_AUDIO_BECOMING_NOISY] — как был, быстрый и точный путь;
 *  2) [AudioDeviceCallback] — система сообщает о любом добавленном или убранном
 *     аудиоустройстве, независимо от того, сочла она маршрут «ушедшим на динамик»
 *     или нет. Пауза, когда убрано устройство, способное нести звук, и ВНЕШНИХ
 *     выходов больше не осталось. Если после ухода одного устройства остался другой
 *     внешний выход — звук по-прежнему слышно, и чтение не трогаем.
 *
 * Уровни API проверены по объявлениям SDK (platforms/android-36/data/api-versions.xml):
 * `registerAudioDeviceCallback`, `getDevices(int)` и `AudioDeviceInfo.isSink()` —
 * since=23, то есть ниже нашей minSdk 24; никаких условий по версии не нужно.
 * Константы типов устройств новее (TYPE_USB_HEADSET — 26, TYPE_HEARING_AID — 28,
 * TYPE_BLE_HEADSET/BLE_SPEAKER — 31, TYPE_DOCK_ANALOG — 34) стоят здесь как
 * compile-time `static final int`: Kotlin подставляет ЧИСЛО в байткод, поля во
 * время программы никто не ищет, поэтому на Android 7 они безопасны. Не обносить
 * их проверками Build.VERSION — от этого смысл не изменится, а чтение споткнётся.
 *
 * Журнал. Каждое событие пишется строкой с тегом `route` и словами, а не числами:
 * в присланном журнале должно быть видно, какое устройство ушло, что осталось и
 * почему чтение встало (или почему НЕ встало). Прежний слушатель не писал ничего —
 * по журналу тестера нельзя было отличить «события не было» от «событие пришло и
 * его проигнорировали».
 */
object HeadsetWatch {

    /** Приложение — нужно внутри обоих слушателей, где своего контекста нет
     *  (у [AudioDeviceCallback] его просто не спрашивают). Тип именно Application:
     *  линт считает поле любого другого Context в статическом объекте утечкой, а
     *  приложение живёт столько, сколько процесс, — держать его можно (тот же
     *  приём в SilentKeepAlive). */
    private var appCtx: Application? = null

    /** Вызывается в главном потоке с причиной по-русски. Владелец (движок чтения)
     *  сам решает: галочка в настройках, состояние чтения, пауза. */
    private var onLost: ((String) -> Unit)? = null

    private var listening = false

    /** Внешние выходы, которые были в момент последнего события. Нужно, чтобы
     *  судить об уходе устройства по факту, а не по догадке. */
    private var sinks: List<AudioDeviceInfo> = emptyList()

    /** Проводные и беспроводные выходы, в которые может идти чтение. Нарочно
     *  список, а не «любой isSink, кроме динамика»: у телефона есть и
     *  TYPE_TELEPHONY, и TYPE_REMOTE_SUBMIX (стриминг на другое приложение), и
     *  TYPE_BUS — считать их «наушниками» нельзя. */
    private fun carriesSound(d: AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_DOCK_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC,
        -> true
        else -> false
    }

    /** Из оставшихся выходов — те, где человека ещё СЛЫШНО чтение. Узнее, чем
     *  [carriesSound]: TYPE_BLUETOOTH_SCO и TYPE_BLE_HEADSET/BLE_SPEAKER сюда не
     *  входят. Причина: у многих наушников и колонок профиль управления (BLE) и
     *  звонокный путь (SCO) живут, даже когда музыку устройство уже не играет —
     *  выключил колонку, а телефон ещё минуту видит «что-то беспроводное». Считать
     *  это «звуку есть куда идти» — значит остаться без паузы ровно там, где тестеры
     *  на неё и жалуются. Если же устройство ушло, а проводные или вторые
     *  bluetooth-наушники остались — звук действительно продолжает быть слышно, и
     *  чтение не трогаем. */
    private fun soundsStillThere(d: AudioDeviceInfo): Boolean = d.isSink && when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_DOCK_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC,
        -> true
        else -> false
    }

    private fun manager(c: Context): AudioManager =
        c.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun externalSinks(c: Context): List<AudioDeviceInfo> =
        runCatching { manager(c).getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { carriesSound(it) } }
            .getOrDefault(emptyList())

    /** Тип устройства словами — для журнала. Число без имени в присланном журнале
     *  бесполезно: по нему не понять, о какой гарнитуре речь. */
    private fun name(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth-гарнитура (A2DP)"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (SCO)"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "проводные наушники с микрофоном"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "проводные наушники"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-гарнитура"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-аудио"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB-аксессуар"
        AudioDeviceInfo.TYPE_HEARING_AID -> "слуховой аппарат"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE гарнитура"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE колонка"
        AudioDeviceInfo.TYPE_DOCK -> "док-станция"
        AudioDeviceInfo.TYPE_DOCK_ANALOG -> "док-станция (аналог)"
        AudioDeviceInfo.TYPE_AUX_LINE -> "линейный вход (AUX)"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "линейный выход"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI (ARC)"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "динамик телефона"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "динамик разговора"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "виртуальный выход"
        AudioDeviceInfo.TYPE_TELEPHONY -> "телефонный тракт"
        AudioDeviceInfo.TYPE_BUS -> "шина (автомобиль)"
        // TYPE_UNKNOWN здесь НЕ назван: аннотация @IntDef у getType() его не
        // включает, и линт ругается «Unexpected constant» (проверено на сборке).
        // Подпись для него выходит из ветки else — на смысл не влияет.
        else -> "неизвестное устройство (тип ${d.type})"
    }

    private fun describe(list: List<AudioDeviceInfo>): String =
        if (list.isEmpty()) "нет" else list.joinToString(", ") { "${name(it)} #${it.id}" }

    /** Одно событие на оба сигнала: сообщаем владельцу причину. */
    private fun lost(c: Context, reason: String) {
        val cb = onLost
        if (cb == null) {
            Diag.log(c, "route", "событие «$reason», а слушать его некому (движок отключён)")
            return
        }
        cb(reason)
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val c = appCtx ?: (context?.applicationContext as? Application) ?: return
            Diag.log(c, "route", "система сказала: звук уходит на динамик телефона")
            lost(c, "звук переключился на динамик телефона")
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            val c = appCtx ?: return
            val came = addedDevices.filter { carriesSound(it) }
            sinks = externalSinks(c)
            if (came.isEmpty()) return
            Diag.log(c, "route", "появилось звуковое устройство: ${describe(came)}; внешние выходы: ${describe(sinks)}")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            val c = appCtx ?: return
            val gone = removedDevices.filter { carriesSound(it) }
            val now = externalSinks(c)
            val before = sinks
            sinks = now
            if (gone.isEmpty()) {
                // Убран вход (микрофон) или то, что чтением не считается.
                Diag.log(c, "route", "убрано устройство без звукового выхода: ${describe(removedDevices.toList())}")
                return
            }
            if (before.isNotEmpty() && gone.none { g -> before.any { it.id == g.id } }) {
                Diag.log(c, "route", "убрано ${describe(gone)} — его в списке выходов и не было, чтения не трогаю")
                return
            }
            // Звук продолжает идти куда-то, где его слышно (вторые наушники, провод,
            // колонка). Ставить паузу нельзя: человек читает дальше.
            if (now.any { soundsStillThere(it) }) {
                Diag.log(
                    c, "route",
                    "убрано ${describe(gone)}, но звук остаётся в ${describe(now.filter { soundsStillThere(it) })} — чтения не трогаю",
                )
                return
            }
            if (now.isNotEmpty()) {
                // Остались только пути, где чтения скорее всего уже не слышно
                // (звоночный SCO, профиль управления BLE) — считаем потерей.
                Diag.log(
                    c, "route",
                    "убрано ${describe(gone)}, остался только ${describe(now)} — где звук, непонятно, ставлю паузу",
                )
                lost(c, "звуковое устройство ${describe(gone)} отключилось")
                return
            }
            Diag.log(c, "route", "убрано ${describe(gone)}, внешнего выхода больше нет — прошу паузу")
            lost(c, "звуковое устройство ${describe(gone)} отключилось, остался только динамик телефона")
        }
    }


    /** Начать следить. Повторный вызов безвреден — слушатели не дублируются.
     *  [onLost] вызывается в главном потоке (оба источника событий висят на
     *  главном лоппере). */
    fun start(c: Context, onLost: (String) -> Unit) {
        appCtx = c.applicationContext as? Application
        this.onLost = onLost
        if (listening) return
        listening = true
        val am = manager(c)
        runCatching {
            ContextCompat.registerReceiver(
                c, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { Diag.log(c, "route", "не удалось принять сигнал о динамике: ${it.message}") }
        runCatching { am.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper())) }
            .onFailure { Diag.log(c, "route", "не удалось наладить слежение за устройствами: ${it.message}") }
        sinks = externalSinks(c)
        Diag.log(c, "route", "слежу за звуком; внешние выходы сейчас: ${describe(sinks)}")
    }

    /** Перестать следить. Вызывать при остановке чтения и при закрытии движка. */
    fun stop(c: Context) {
        if (!listening) return
        listening = false
        runCatching { c.unregisterReceiver(noisyReceiver) }
        runCatching { manager(c).unregisterAudioDeviceCallback(deviceCallback) }
        onLost = null
        appCtx = null
        Diag.log(c, "route", "слежение за звуком снято")
    }

    /** Текущее состояние словами — для команды самопроверки [TestHooks] и для
     *  журнала: каким маршрутом пользуется чтение прямо сейчас. */
    fun status(c: Context): String {
        val now = externalSinks(c)
        return "слежу ${if (listening) "да" else "нет"}; внешние выходы: ${describe(now)}"
    }
}
