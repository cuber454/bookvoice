package com.cuber.bookvoice

import android.content.Context
import androidx.core.content.edit

/**
 * ПЕРЕНОС УЧЁТНЫХ ДАННЫХ В ЗАЩИЩЁННЫЙ ФАЙЛ (08.12.2026, просьба Сержа от 29.11:
 * «вынести учётные данные в отдельный файл настроек и исключить его из
 * системного облачного бэкапа»).
 *
 * Мобильный Android с allowBackup=true умеет сам запасовать настройки приложения
 * в облако (Google One). Пока пароли и токены лежали в общем файле «reader»,
 * вместе с настройками шрифта туда мог уехать и пароль «Моей полки», и токен
 * Яндекс.Диска — уже вне нашей песочницы. Теперь они живут в файле «auth», а
 * манифест исключает его из облачного бэкапа (res/xml/data_extraction_rules.xml
 * и backup_rules.xml).
 *
 * Перенос делаем ОДИН раз на старте процесса ([BookVoiceApp.onCreate]), чтобы
 * секреты покинули «reader» сразу после обновления, а не при первом входе в
 * библиотеку. Флаг переноса лежит в «auth» — повторные запуски ничего не
 * трогают. Что переезжает:
 * - opds_auth_map (карта входов OPDS, собрано 06.12) и прежняя единственная
 *   пара opds_auth_host/opds_auth_login/opds_auth_pass;
 * - opds_auth_asked — список хостов, просивших вход (не секрет, но относится
 *   к входу, едет рядом);
 * - yandex_token / yandex_user / yandex_verifier / yandex_state.
 * Аккаунт Google не трогаем: токен хранит сам сервис Google, у нас только
 * адрес почты, а без него вход надо было бы проходить заново.
 */
object AuthStore {

    private const val MARK = "auth_migrated_v1"

    private val MOVED = listOf(
        "opds_auth_map", "opds_auth_host", "opds_auth_login", "opds_auth_pass",
        "opds_auth_asked",
        "yandex_token", "yandex_user", "yandex_verifier", "yandex_state",
    )

    fun migrate(c: Context) {
        val auth = c.getSharedPreferences("auth", Context.MODE_PRIVATE)
        if (auth.getBoolean(MARK, false)) return
        val reader = c.getSharedPreferences("reader", Context.MODE_PRIVATE)
        val ed = auth.edit()
        var moved = 0
        for (k in MOVED) {
            val v = reader.all[k] ?: continue
            when (v) {
                is String -> ed.putString(k, v)
                else -> continue
            }
            moved++
        }
        ed.putBoolean(MARK, true)
        ed.apply()
        if (moved > 0) {
            reader.edit {
                for (k in MOVED) remove(k)
            }
        }
        Diag.log(c, "auth", "учётные данные: перенесено ключей $moved, дальше — в «auth» (вне облачного бэкапа)")
    }
}
