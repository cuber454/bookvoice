package com.cuber.bookvoice

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.core.content.edit

/**
 * СКОЛЬКО ЧЕЛОВЕК ЧИТАЕТ СЕГОДНЯ (08.12.2026, окно «Книга и место»).
 *
 * Время считается по флагу чтения движка ([ReaderEngine.playing]): начался
 * голос — держим засечку, встал — дописали минуты в корзину дня. Это НЕ
 * хронометраж экрана: телефон в кармане с паузой не считается, а чтение фоном
 * (карточка шторки, закрытое окно) — считается, потому что человек слушает.
 *
 * Корзины живут в prefs «reader», ключ day_ггггммдд — миллисекунды. Держим
 * семь последних дней: окно показывает только сегодня, а дальше пусть растёт
 * недельная статистика, если когда-нибудь понадобится. Ночь посреди сессии:
 * минуты сессии НЕ делим пополам (угадывать нечем) — сессия, начатая вчера,
 * на счёт не влияет, а новая начнётся уже в сегодняшнюю корзину.
 */
object DayRead {
    private const val PREFS = "reader"
    private const val KEY_PREFIX = "day_"
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)

    @Volatile private var sinceMs = 0L
    @Volatile private var sinceDay = ""

    /** Зовётся из сеттера [ReaderEngine.playing]: true — чтение пошло,
     *  false — встало. */
    @Synchronized
    fun note(c: Context, on: Boolean) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = dayFmt.format(Date())
        if (on) {
            sinceMs = SystemClock.elapsedRealtime()
            sinceDay = today
            return
        }
        val start = sinceMs
        val day = sinceDay
        sinceMs = 0L
        sinceDay = ""
        if (start == 0L || day.isEmpty() || day != today) return
        val add = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
        p.edit { putLong(KEY_PREFIX + day, get(p, day) + add) }
        trim(p, today)
    }

    /** Минуты, прочитанные СЕГОДНЯ, вместе с текущей незакрытой сессией. */
    @Synchronized
    fun todayMinutes(c: Context): Int {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = dayFmt.format(Date())
        var ms = get(p, today)
        val s = sinceMs
        if (s != 0L && sinceDay == today) ms += (SystemClock.elapsedRealtime() - s)
        return (ms / 60_000L).toInt()
    }

    private fun get(p: SharedPreferences, day: String): Long =
        p.getLong(KEY_PREFIX + day, 0L)

    /** Старше недели — до свидания. */
    private fun trim(p: SharedPreferences, today: String) {
        val cut = System.currentTimeMillis() - 7L * 86_400_000L
        val ed = p.edit()
        var touched = false
        for (k in p.all.keys) {
            if (!k.startsWith(KEY_PREFIX) || k == KEY_PREFIX + today) continue
            val d = runCatching { dayFmt.parse(k.removePrefix(KEY_PREFIX))?.time }.getOrNull()
                ?: continue
            if (d < cut) { ed.remove(k); touched = true }
        }
        if (touched) ed.apply()
    }
}
