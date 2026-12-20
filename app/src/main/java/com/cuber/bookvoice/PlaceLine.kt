package com.cuber.bookvoice

import android.content.Context
import androidx.core.content.edit

/**
 * ЧТО ПИСАТЬ В СТРОКЕ МЕСТА на экране книги (12.11.2026, просьба Сержа).
 *
 * История: 30.10.2026 Серж попросил убрать номер предложения из строки места
 * («· 271 из 614» — номера ничего не говорят), 12.11.2026 попросил вернуть:
 * «чтобы предложение тоже показывало, сколько прочитано — глава 5, предложение
 * 185». Чтобы не переделывать это в третий раз по вкусу, выбор отдан человеку.
 *
 * 16.12.2026 (просьба Сержа): общий процент в этой строке дублировал общий процент
 * в строке «прочитано/осталось», а толку от него в строке места мало — там человек
 * спрашивает «далеко ли до КОНЦА ГЛАВЫ». Теперь три формы:
 *
 * - `BOTH` — «Глава 5 · предложение 43 · 19% главы» (по умолчанию);
 * - `FRACTION` — «Глава 5 · предложение 43 из 222» — та самая форма, которую
 *   просили убрать в 30.10 и которую теперь слышно иначе: число говорит ещё и о
 *   размере главы;
 * - `CHAPTER` — «Глава 5 из 21» — без строки предложения вовсе.
 *
 * Общий процент при этом остаётся там, где ему и место: на ползунке перемотки
 * (он говорит ровно то число, что уезжает в запись книги) и — если ползунок
 * спрятан — в строке времени (см. [MainActivity.updateStats]).
 *
 * Строку собирает [ReaderEngine.chapterPlaceLine], а показывает
 * `MainActivity.updatePosition`. Карточка в шторке и объявление места кнопкой
 * гарнитуры этой настройки НЕ слушают: там предложения не показываем.
 */
object PlaceLine {

    /** Ключ в тех же prefs «reader», что и прочие настройки чтения. */
    const val KEY = "place_line_mode"

    private const val BOTH = "both"
    private const val FRACTION = "fraction"
    private const val CHAPTER = "chapter"

    /** Значения в порядке показа в диалоге: он же порядок строк. */
    val VALUES = listOf(BOTH, FRACTION, CHAPTER)

    /** Подписи пунктов говорят, что человек УВИДИТ в строке. */
    fun labelRes(value: String): Int = when (value) {
        CHAPTER -> R.string.place_line_chapter
        FRACTION -> R.string.place_line_fraction
        else -> R.string.place_line_both
    }

    /** Что выбрано сейчас. Незнакомое значение (prefs с будущей версии) читаем
     *  как «глава и предложение», а не падаем. */
    fun value(ctx: Context): String {
        val v = prefs(ctx).getString(KEY, BOTH)
        return if (v in VALUES) v!! else BOTH
    }

    fun set(ctx: Context, value: String) {
        prefs(ctx).edit { putString(KEY, value) }
    }

    /** Показывать ли номер предложения. */
    fun withSentence(ctx: Context): Boolean = value(ctx) != CHAPTER

    /** «предложение 43 из 222» вместо «предложение 43» (16.12.2026). */
    fun withOfTotal(ctx: Context): Boolean = value(ctx) == FRACTION

    /** Проценты внутри главы — только в форме `BOTH` (16.12.2026). */
    fun withChapterPercent(ctx: Context): Boolean = value(ctx) == BOTH

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("reader", Context.MODE_PRIVATE)
}
