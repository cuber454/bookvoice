package com.cuber.bookvoice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * КНОПКИ ДЛЯ САМОПРОВЕРКИ (24.10.2026).
 *
 * Зачем. Журнал программы лежит в приватной папке приложения, а `run-as` на
 * телефоне Сержа не работает (SELinux: `targetSdkVersion=36:fromRunAs`), поэтому
 * журнал обычно видит только сам Серж. Из-за этого любую проверку приходилось
 * делать его руками: включи галочку, нажми читать, пришли журнал. А он просил
 * («Давай тогда делай сам») проверять самому, где не нужно его ухо.
 *
 * Что делает. Принимает широковещательные команды через adb и отвечает строкой в
 * logcat с тегом [Diag.LOGCAT_TAG]:
 *
 * ```
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.mirror --ez on true
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.broken --ez on true
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.read
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.pause
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.state
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.route
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.route --ez fake true
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.webdav --ez check true
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.webdav --ez sync true
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.update
 * adb shell am broadcast -a com.cuber.bookvoice.TEST.update --es offer 0.9.11 --es url https://...
 * ```
 *
 * ВАЖНО, ЧЕГО ЗДЕСЬ НЕТ И НЕ ДОЛЖНО БЫТЬ: команд, которые чистят библиотеку,
 * меняют настройки чтения, голос или файлы. Только две ручки (зеркало журнала и
 * проверка «сломанный движок»), чтение/пауза и ответ о состоянии. Ошибка в
 * команде не должна стоить человеку книги.
 */
class TestHooks : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            ACTION_MIRROR -> {
                Diag.mirrorToLogcat = intent.getBooleanExtra(EXTRA_ON, true)
                // Сначала включаем зеркало, потом пишем — иначе эта строка в
                // logcat не попадёт.
                Diag.log(app, "test", "зеркало журнала в logcat: ${if (Diag.mirrorToLogcat) "включено" else "выключено"}")
                if (!Diag.mirrorToLogcat) {
                    Log.i(Diag.LOGCAT_TAG, "test: зеркало выключено")
                }
            }

            ACTION_BROKEN -> {
                // 29.10.2026: сама проверка удалена вместе со строками в опытных
                // настройках. Команду оставляем как вежливый ответ, а не молчание:
                // Серж (и я) можем позвать её из старых привычек.
                Diag.log(app, "test", "проверка «сломанный движок» удалена: так больше нельзя")
            }

            ACTION_READ -> {
                val l = MediaSessionService.listener
                if (l == null) {
                    Diag.log(app, "test", "команда «читать»: читалка не подключена (книга не открыта)")
                } else {
                    Diag.log(app, "test", "команда «читать» из проверки")
                    l.onMediaPlay()
                }
            }

            ACTION_PAUSE -> {
                val l = MediaSessionService.listener
                Diag.log(app, "test", "команда «пауза» из проверки")
                l?.onMediaPause()
            }

            ACTION_LOG -> {
                // ВЫГРУЗИТЬ ЖУРНАЛ В LOGCAT. Журнал лежит в приватной папке
                // приложения: без этого его видит только Серж, а вопрос «что было
                // в тот момент» решается секундами.
                //
                // `--ei lines N` — сколько строк, `--ei skip M` — сколько строк
                // ПРОПУСТИТЬ от конца (чтобы листать журнал назад). Выдаём пачками
                // по 40 строк с паузой: logd режет бурст (из 300 строк разом
                // доходило 95 — проверено 24.10.2026).
                Diag.mirrorToLogcat = true
                val want = intent.getIntExtra("lines", 120).coerceIn(20, 4000)
                val skip = intent.getIntExtra("skip", 0).coerceAtLeast(0)
                val f = java.io.File(app.filesDir, "diag.log")
                val all = runCatching { f.readLines() }.getOrDefault(emptyList())
                val end = (all.size - skip).coerceAtLeast(0)
                val start = (end - want).coerceAtLeast(0)
                val slice = if (end > start) all.subList(start, end) else emptyList()
                Log.i(
                    Diag.LOGCAT_TAG,
                    "test: журнал, строки $start…$end из ${all.size} (skip=$skip)",
                )
                Thread {
                    for ((idx, line) in slice.withIndex()) {
                        Log.i(Diag.LOGCAT_TAG, line)
                        if (idx % 40 == 39) runCatching { Thread.sleep(300) }
                    }
                }.start()
            }

            ACTION_GOTO -> {
                // Перейти к месту в открытой книге: `--ei ch 0 --ei s 0` — начало.
                // Нужно, чтобы проверять чтение там, где впереди много фраз (после
                // «убегания» книга стоит на последней странице).
                val ch = intent.getIntExtra("ch", 0)
                val s = intent.getIntExtra("s", 0)
                Diag.log(app, "test", "команда «перейти»: глава $ch, предложение $s")
                ReaderEngine.goTo(ch, s)
            }

            ACTION_STATE -> {
                val p = ReaderEngine.player
                Diag.log(
                    app, "test",
                    "состояние: читалка ${if (ReaderEngine.book != null) "с книгой" else "без книги"}; " +
                        "карточка ${if (MediaSessionService.isUp()) "поднята" else "не поднята"}; " +
                        "движок ${p?.enginePackage ?: "системный"}; " +
                        "играет ${if (ReaderEngine.playing) "да" else "нет"}; " +
                        "зеркало ${if (Diag.mirrorToLogcat) "включено" else "выключено"}",
                )
            }

            ACTION_ROUTE -> {
                // КУДА ИДЁТ ЗВУК ЧТЕНИЯ (18.12.2026, жалоба двух тестеров на
                // bluetooth). Одна строка отвечает на всё, чего не хватало в их
                // журналах: слушает ли читалка перемены маршрута, какие внешние
                // выходы система видит, стоит ли галочка «становиться на паузу без
                // наушников» и идёт ли чтение.
                //
                // `--ez fake true` — пройти наш путь остановки НАМЕРЕННО, как при
                // настоящей потере гарнитуры: на эмуляторе bluetooth-аудио нет, а
                // проверять надо именно нашу часть (слушатель навешен, галочка
                // учтена, чтение встаёт).
                Diag.mirrorToLogcat = true
                val on = app.getSharedPreferences("reader", Context.MODE_PRIVATE)
                    .getBoolean(MainActivity.KEY_PAUSE_HEADSET, true)
                Diag.log(
                    app, "route",
                    "самопроверка: ${HeadsetWatch.status(app)}; галочка «останавливать чтение без наушников» " +
                        (if (on) "включена" else "снята") + "; чтение " +
                        (if (ReaderEngine.playing) "идёт" else "стоит"),
                )
                if (intent.getBooleanExtra("fake", false)) {
                    Diag.log(app, "route", "самопроверка: притворяюсь, что звук ушёл в динамик")
                    ReaderEngine.testRouteLost()
                }
            }

            ACTION_WEBDAV -> {
                // СВОЙ СЕРВЕР (24.12.2026). Самопроверка WebDAV: что задано,
                // пускает ли сервер и что лежит в папке. Нужна, чтобы разбирать
                // чужой NextCloud по журналу, а не угадывать: у каждого человека
                // там свой Apache, свой прокси и свои права на запись.
                //
                // `--ez check true` — проверить доступ и завести папки.
                // `--ez sync true` — проверить и провести полный прогон вместе с
                //      книгами, чтобы одним заходом увидеть весь путь: список,
                //      заливку, забор и перенос убранного в корзину.
                // Сеть — из фонового потока: прогон с книгами длится минуты.
                Diag.mirrorToLogcat = true
                val base = WebDav.url(app)
                Diag.log(
                    app, "webdav",
                    "самопроверка: адрес ${base?.let { WebDav.brief(it) } ?: "не задан"}; " +
                        "вход " + (if (WebDav.user(app) == null) "без имени" else "с именем") +
                        "; пароль " + (if (WebDav.hasPass(app)) "задан" else "не задан") +
                        "; место синхронизации: ${SyncStore.kind(app)}",
                )
                val wantCheck = intent.getBooleanExtra("check", false)
                val wantSync = intent.getBooleanExtra("sync", false)
                if (!wantCheck && !wantSync) return
                Thread {
                    val err = WebDav.check(app)
                    if (err != null) {
                        Diag.log(app, "webdav", "проверка не прошла: $err")
                    } else {
                        val docs = WebDav.listSync(app)
                        val books = WebDav.listBooks(app)
                        Diag.log(
                            app, "webdav",
                            "проверка: сервер отвечает, писать можно; файлов синхронизации " +
                                "${docs.list.size}${docs.error?.let { " (список не полон: $it)" } ?: ""}, " +
                                "книг ${books.list.size}${books.error?.let { " (список не полон: $it)" } ?: ""}",
                        )
                        books.list.take(12).forEach {
                            Diag.log(app, "webdav", "книга на сервере: ${it.name}, ${it.size}Б")
                        }
                    }
                    if (wantSync && err == null) {
                        val r = SyncStore.sync(app, withBooks = true)
                        Diag.log(
                            app, "webdav",
                            "прогон: мест ${r.got}/${r.sent}, цитат ${r.quotes}, " +
                                "книг залито ${r.booksUp} (сбоев ${r.booksFailed}), " +
                                "убрано с полки ${r.gone}, в корзину ${r.moved}, " +
                                "ошибка: ${r.error ?: "нет"}; итог: ${SyncStore.lastResult(app)}",
                        )
                    }
                }.start()
            }

            ACTION_UPDATE -> {
                // АВТООБНОВЛЕНИЕ (24.12.2026): что видно о проверке из журнала —
                // флажок, день последней сверки, отклонённая версия и ждущая
                // показа. `--es offer <версия>` — притвориться, что GitHub нашёл
                // новый выпуск (адрес берётся настоящий, из последнего релиза):
                // предложение сохранится и всплывёт на первом же праздном показе
                // полки — тем же путём, каким оно всплывает по-настоящему.
                Diag.mirrorToLogcat = true
                val p = app.getSharedPreferences("reader", Context.MODE_PRIVATE)
                Diag.log(
                    app, "update",
                    "самопроверка: авто " + (if (UpdateFlow.isAuto(app)) "включено" else "выключено") +
                        "; сверялись " + (p.getString("update_auto_last_day", null) ?: "никогда") +
                        "; отклонена " + (p.getString("update_offered_version", null) ?: "нет") +
                        "; ждёт показа " + (p.getString("update_pending_version", null) ?: "ничего"),
                )
                intent.getStringExtra("offer")?.let { ver ->
                    val url = intent.getStringExtra("url").orEmpty()
                    if (url.startsWith("https://")) {
                        UpdateFlow.testOffer(app, ver, url)
                    } else {
                        Diag.log(app, "update", "самопроверка: адрес не https — притворство отброшено")
                    }
                }
            }

            ACTION_LIB -> {
                // ВЫГРУЗИТЬ СПИСОК БИБЛИОТЕКИ В LOGCAT (29.10.2026, просьба Сержа:
                // «проверь, все ли книги из папки в библиотеке»). library.json лежит
                // в приватной папке приложения, а `run-as` на его прошивке запрещён
                // (SELinux), поэтому наружу записи отдаём журналом: имя + адрес.
                // Сравнивать с папкой книг — по адресу, а не по названию.
                Diag.mirrorToLogcat = true
                val lib = runCatching { BookStore.all(app) }.getOrDefault(emptyList())
                Log.i(Diag.LOGCAT_TAG, "test: книг в библиотеке ${lib.size}")
                Thread {
                    for ((idx, rec) in lib.withIndex()) {
                        // 29.10.2026: к имени добавили название и статус — по ним
                        // видно «пустую строку полки» (запись без названия) и то, в
                        // какой вкладке книга оказалась.
                        Log.i(
                            Diag.LOGCAT_TAG,
                            "lib: ${rec.name} | ${rec.uri} | ${rec.displayTitle} | ст.${rec.status}"
                        )
                        if (idx % 40 == 39) runCatching { Thread.sleep(300) }
                    }
                }.start()
            }

            // ПРОВЕРКА ЭКРАНА «ДОСТУП КО ВСЕМ ФАЙЛАМ» (24.10.2026). Нужна потому,
            // что Серж жалуется: приложение говорит, что доступа нет, а само
            // никуда не заходит. Своими руками это не проверить (на телефоне доступ
            // может быть уже выдан), а командой — видно и строку журнала, и то, какой
            // именно из трёх экранов открылся (см. [AllFiles.openSettings]).
            ACTION_ALLFILES -> {
                Diag.log(
                    app, "test",
                    "проверка экрана доступа: сейчас доступ " +
                        if (AllFiles.granted(app)) "ЕСТЬ" else "НЕ ДАН",
                )
                AllFiles.openSettings(app)
            }

            // ЧТО СЛЫШИТ ДИКТОР НА ЭКРАНЕ (16.12.2026). Обходим показанное окно и
            // пишем по строке на каждый доступный узел: текст, роль, состояние
            // тумблера, заголовок ли это и СОСТОЯНИЕ РАСКРЫТИЯ (нужно для
            // сворачиваемых серий на полке). Наружу отдаём журналом: `uiautomator
            // dump` ни пояснений, ни раскрытия не показывает, а на телефоне Сержа
            // он ещё и рвёт доступность TalkMan.
            ACTION_A11Y -> {
                val a = SectionActivity.live?.get()
                if (a == null) {
                    Diag.log(app, "test", "экрана нет — окно-секция не показано")
                    return
                }
                a.runOnUiThread {
                    val root = a.window?.decorView
                    if (root == null) {
                        Diag.log(app, "test", "нет decorView — экран не готов")
                        return@runOnUiThread
                    }
                    Diag.mirrorToLogcat = true
                    Diag.log(app, "a11y", "экран: ${a.javaClass.simpleName}")
                    walkA11y(app, root, 0)
                }
            }

            else -> Diag.log(app, "test", "неизвестная команда: ${intent.action}")
        }
    }

    /** Рекурсивный обход ради [ACTION_A11Y]: узлы идут в порядке обхода диктора. */
    private fun walkA11y(ctx: Context, v: android.view.View, depth: Int) {
        if (v.visibility != android.view.View.VISIBLE) return
        // Узел берём через compat: платформенные `obtain(View)` и `recycle()`
        // устарели (с Android 13 узлы собирает сборщик мусора, вручную их не
        // освобождать), а сам обход только читает, что увидел бы диктор.
        val node = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.obtain(v)
        val info = node.unwrap()
        v.onInitializeAccessibilityNodeInfo(info)
        if (node.isImportantForAccessibility) {
            val cls = node.className?.toString()?.substringAfterLast('.') ?: "view"
            val text = node.text?.toString()?.replace("\n", " ⏎ ")
            val hint = node.hintText?.toString()
            Diag.log(
                ctx, "a11y",
                "  ".repeat(depth) + "$cls: ${text ?: node.contentDescription ?: "—"}" +
                    (if (hint.isNullOrEmpty()) "" else " | пояснение: $hint") + flagsOf(node),
            )
        }
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) walkA11y(ctx, v.getChildAt(i), depth + 1)
        }
    }

    /** Флаги узла словами: включено/выключено, нажимается, заголовок, развернуто.
     *  Всё читаем через compat — он же и расставляет состояние раскрытия
     *  (см. `applyExpandedState` в A11y.kt), и сам решает, что доступно на этой
     *  версии Android: `isHeading` там появился в API 28, `expandedState` — в 36. */
    private fun flagsOf(node: androidx.core.view.accessibility.AccessibilityNodeInfoCompat): String {
        val sb = StringBuilder()
        if (node.isCheckable) {
            // Булев `isChecked` устарел и в платформе, и в compat: состояние
            // галочки теперь трёхзначное (выключено / включено / частично).
            when (node.checked) {
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE ->
                    sb.append(" [включено]")
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_PARTIAL ->
                    sb.append(" [частично]")
                else -> sb.append(" [выключено]")
            }
        }
        if (node.isClickable) sb.append(" [нажимается]")
        if (node.isHeading) sb.append(" [заголовок]")
        var state = node.expandedState
        if (state == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_UNDEFINED) {
            // До Android 16 старый булев флаг мог быть проставлен не через compat.
            state = runCatching {
                val m = android.view.accessibility.AccessibilityNodeInfo::class.java
                    .getMethod("isExpanded")
                if (m.invoke(node.unwrap()) == true)
                    androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_FULL
                else androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_COLLAPSED
            }.getOrDefault(state)
        }
        when (state) {
            // Значения констант: COLLAPSED=1, PARTIAL=2, FULL=3 — берём именами,
            // а не числами (наугад угаданная цифра показала бы обратное).
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_FULL ->
                sb.append(" [развернуто]")
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_COLLAPSED ->
                sb.append(" [свернуто]")
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.EXPANDED_STATE_PARTIAL ->
                sb.append(" [развернуто частично]")
        }
        return sb.toString()
    }

    companion object {
        private const val EXTRA_ON = "on"

        const val ACTION_MIRROR = "com.cuber.bookvoice.TEST.mirror"
        const val ACTION_BROKEN = "com.cuber.bookvoice.TEST.broken"
        const val ACTION_READ = "com.cuber.bookvoice.TEST.read"
        const val ACTION_PAUSE = "com.cuber.bookvoice.TEST.pause"
        const val ACTION_STATE = "com.cuber.bookvoice.TEST.state"
        const val ACTION_LOG = "com.cuber.bookvoice.TEST.log"
        const val ACTION_GOTO = "com.cuber.bookvoice.TEST.goto"
        const val ACTION_ALLFILES = "com.cuber.bookvoice.TEST.allfiles"
        const val ACTION_LIB = "com.cuber.bookvoice.TEST.lib"
        const val ACTION_A11Y = "com.cuber.bookvoice.TEST.a11y"
        const val ACTION_ROUTE = "com.cuber.bookvoice.TEST.route"
        const val ACTION_WEBDAV = "com.cuber.bookvoice.TEST.webdav"
        const val ACTION_UPDATE = "com.cuber.bookvoice.TEST.update"
    }
}
