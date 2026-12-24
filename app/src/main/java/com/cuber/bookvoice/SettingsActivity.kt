package com.cuber.bookvoice

import android.Manifest
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.speech.tts.Voice
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.widget.SwitchCompat
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import com.cuber.bookvoice.databinding.ActivitySettingsBinding
import com.cuber.bookvoice.unlock.Unlock
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import androidx.core.net.toUri

/** Разделы настроек (0.3.32): главный экран — список групп, внутри — свой короткий список. */
private enum class Group(@param:StringRes val titleRes: Int, @param:StringRes val hintRes: Int) {
    VOICE(R.string.settings_group_voice, R.string.settings_group_voice_hint),
    READING(R.string.settings_group_reading, R.string.settings_group_reading_hint),
    /** 30.10.2026: отдельный раздел про вид — «то самое место», где человек сразу
     *  поймёт, что тут про шрифт, контраст, подсветку и цвет кнопок. Прежде это
     *  лежало в «Экране книги» вместе с галочками «что показывать», то есть две
     *  разные вещи в одном разделе. */
    APPEARANCE(R.string.settings_group_appearance, R.string.settings_group_appearance_hint),
    READER(R.string.settings_group_reader, R.string.settings_group_reader_hint),
    START(R.string.settings_group_start, R.string.settings_group_start_hint),
    LIBRARY(R.string.settings_group_library, R.string.settings_group_library_hint),
    DIAG(R.string.settings_group_diag, R.string.settings_group_diag_hint),
    // Скрытый раздел (06.10.2026): в корне его видно, только когда включён
    // экспериментальный режим ([ExpertPrefs], семь нажатий по строке версии в
    // «О программе»). Стоит последним — обычному человеку он не мешает.
    EXPERIMENTAL(R.string.settings_group_experiment, R.string.settings_group_experiment_hint),
}

private enum class Subsection(val parent: Group) {
    BACKUP(Group.LIBRARY), SYNC(Group.LIBRARY), SHOW(Group.READER),
    /** «Системные кнопки» внутри «Экрана книги» (20.12.2026, просьба Сержа):
     *  прежняя кнопка-цикл из трёх значений стала подразделом, где выбранный
     *  способ помечен. */
    BARS(Group.READER),
}

/**
 * Экран «Настройки» (0.3.17) — с msg1676+ страница живёт В СВОЁМ окне-секции
 * (редизайн: Настройки открываются окном ПОВЕРХ полки, как книга). Ридер и
 * библиотека читают общие prefs "reader" при старте/возобновлении, поэтому
 * изменения применяются при следующем входе в книгу.
 */
class SettingsActivity(private val act: SettingsWindowActivity) {

    // Страница живёт В СВОЁМ окне-секции SectionActivity (редизайн msg1676+): у
    // страницы нет своего Activity — все службы (контекст, prefs, пикеры,
    // диалоги, запуск окон) идут через окно [act]. Каждое открытие окна строит
    // страницу заново — вход всегда начинается с корневого меню разделов.
    private lateinit var binding: ActivitySettingsBinding

    private val contentResolver get() = act.contentResolver
    private val packageName get() = act.packageName
    private val packageManager get() = act.packageManager
    private val filesDir get() = act.filesDir

    private fun getString(resId: Int, vararg formatArgs: Any): String =
        act.getString(resId, *formatArgs)

    private fun runOnUiThread(block: () -> Unit) = act.runOnUiThread {
        if (!act.isFinishing && !act.isDestroyed) block()
    }
    private fun startActivity(intent: Intent) = act.startActivity(intent)
    private fun checkSelfPermission(permission: String): Int = act.checkSelfPermission(permission)

    private val prefs by lazy { act.getSharedPreferences("reader", Context.MODE_PRIVATE) }


    // Строки-резюме, обновляются после выбора (стартовый экран, шаг, папка, сортировка).
    private var startRow: Button? = null
    private var exitRow: Button? = null
    private var playLongRow: Button? = null  // msg2695/2699: долгое нажатие «▶»
    private var jumpFwdRow: Button? = null   // msg5234: прыжок — число вперёд
    private var jumpBackRow: Button? = null  // msg5234: прыжок — число назад
    private var folderRow: Button? = null
    private var scanFoldersRow: Button? = null
    private var allFilesRow: Button? = null
    private var bgRow: Button? = null
    private var dictRootRow: Button? = null
    private var dlFormatRow: Button? = null
    // Строки-резюме назначенных жестов (#77).
    private var gestureRightRow: Button? = null
    private var gestureLeftRow: Button? = null
    // msg5266: восемь строк действий кнопок читалки — по две на кнопку (короткое
    // и долгое нажатие). Подпись постоянная («нижняя левая: долгое нажатие»),
    // меняется только значение, поэтому храним её рядом с кнопкой.
    // msg5707: галочки «кнопка видна» в этот список не входят — у них подпись
    // постоянная (по месту кнопки), обновлять в refreshRows нечего.
    private val buttonActionRows = ArrayList<ButtonActionRow>()

    /** Строка-резюме одного действия кнопки читалки (msg5266): ключ настройки,
     *  значение по умолчанию и постоянная подпись строки. [uiKey] — ключ
     *  «показывать кнопку»: по нему строка говорит, что кнопка спрятана
     *  (0.4.86, msg7026), — иначе, убрав галочку из этого подраздела, человек
     *  потерял бы связь между кнопкой и её действиями. */
    private class ButtonActionRow(
        val key: String,
        val def: String,
        val title: String,
        val button: Button,
        val uiKey: String,
    )
    // 0.4.86 (msg7026): строка «Что показывать в книге» в «Экране книги» —
    // открывает подраздел со всеми галочками видимости.
    private var showGroupRow: Button? = null
    // Строки-резюме кнопок гарнитуры „назад/вперёд“ (msg2136).
    private var headsetPrevRow: Button? = null
    private var headsetNextRow: Button? = null
    // 20.12.2026 (просьба Сержа): подраздела «Кнопки и жесты» внутри «Управления»
    // больше нет — раздел называется «Кнопки и жесты» и содержит всё сразу, поэтому
    // строка-переход controlsGroupRow удалена.
    // Строки-резюме блока «После звонка» (#98).
    private var afterCallRow: Button? = null
    // Строка-резюме «Отступать назад при старте» (msg2093, раздел «Чтение»).
    private var startRewindRow: Button? = null
    // 30.09.2026: строки-выборы раздела «Чтение» вместо пачек галочек. С 20.12.2026
    // строка-выбор «читать сразу после перехода» убрана: одна галочка пишет все пять
    // ключей (см. [addCheckMulti]). Строки «что останавливает чтение» и «что
    // прокрутка делает с местом и голосом» в тот же вечер стали тремя галочками и
    // одной галочкой: окна у них больше нет.
    // 29.10.2026: строки «Пауза между фразами» здесь больше нет — она переехала
    // в набор «Голос» (только для способа «файлами», см. VoicePicker.pauseRow).
    // 06.10.2026: строки-значения раздела «Экспериментальные настройки». Держим
    // ссылки, чтобы после выбора в диалоге переписать ТОЛЬКО текст строки: при
    // пересборке раздела фокус диктора улетал (жалоба Сержа: «нажал, значение
    // изменилось, а фокус куда-то улетел»).
    private var experimentDepthRow: Button? = null
    private var experimentOneRow: Button? = null
    // 24.10.2026: строка «Срок ожидания сетевого голоса» убрана по просьбе Сержа.
    // Поле оставлено пустым нарочно: [refreshRows] пишет его текст через `?.`, и
    // вернуть строку — одна строка кода.
    // 24.10.2026: сколько раз повторять запрос к сетевому голосу.
    private var netRetriesRow: Button? = null
    // 24.10.2026, вечер: строка-ответ «каким способом читаю» (см. [ReadingMode]) —
    // СНОВА за дверью опытных настроек (жалоба Сержа: «эту настройку надо занести в
    // скрытые эту строчку»). Утром того же дня её выносили в подраздел
    // «Альтернативное чтение», но обычному человеку длинный разбор «файлами: так
    // выбрано строкой „Читать файлами“; движок … файлы отдаёт» в настройках мешает:
    // способ он и так понимает по галочке, а разбор нужен владельцу. Сама галочка
    // «Читать файлами» остаётся в подразделе «Альтернативное чтение», и её вторая
    // строка — снова обычная подсказка, а не ответ [ReadingMode].

    // 29.10.2026: подраздела «Альтернативное чтение» больше нет (см. [refreshRows]).
    // Строка-ответ «каким способом читаю» осталась — она живёт в опытных настройках
    // ([buildExperimentalGroup]), а текст ей пишет [refreshRows].
    private var altModeRow: Button? = null

    // 24.10.2026: вместо двух галочек про прокрутку («Прокручивать экран за
    // чтением» и «Читать с того места, куда прокрутил») — одна строка о том, ГДЕ
    // держать читаемое предложение (Серж: «очень много настроек получается»).
    // 30.10.2026: и этой строки нет — тестер попросил убрать («чтобы меньше было
    // путаницы»): читаемое при переходах встаёт наверх, а по ходу чтения страница
    // переворачивается сама.
    // 29.10.2026: строк движков и папки «Движки» больше нет — способ чтения
    // выбирается руками на пару «движок + голос» в наборе «Голос» ([ReadWay]).
    // 30.09.2026: строка «Громкость тихого потока» — уровень того самого
    // неслышного звука, который держит звуковой тракт открытым (раздел «Чтение»).
    private var silentLevelRow: Button? = null
    // msg5931: строка «Системные кнопки» в разделе «Экран книги» — показывать /
    // скрывать во время чтения / скрывать, пока открыта книга.
    private var readerBarsRow: Button? = null
    /** Строки подраздела «Системные кнопки» (20.12.2026): чтобы пометить выбранный
     *  способ сразу, не пересобирая экран (пересборка сбросила бы фокус диктора). */
    private val barRows = ArrayList<RadioButton>()
    // 15.10.2026: строка «Разбор книги» (раздел «Чтение»). Подсказка строки
    // называет ВЫБРАННЫЙ режим, поэтому ссылку держим: после выбора в диалоге
    // переписываем только её текст ([refreshRows]), иначе подпись осталась бы
    // прежней и выглядело бы, будто настройка не работает.
    private var parseModeRow: Button? = null
    // Строки-кнопки вкладок Библиотеки (#97): id режима → кнопка «<Имя>: показана/скрыта».
    private val tabRowButtons = ArrayList<Pair<Int, Button>>()
    private var resetTabsRow: Button? = null
    // Резервная копия (#100): папка и частота (строка-резюме).
    private var backupDirRow: Button? = null
    // 0.4.86 (msg7020): строка «Резервные копии» в «Библиотеке» — открывает
    // подраздел; туда же возвращает фокус «назад» из подраздела.
    private var backupGroupRow: Button? = null
    // msg6046…6078: синхронизация чтения между устройствами. 28.09.2026 место
    // синхронизации выбирает владелец: строка «Куда синхронизировать», строка
    // выбранного места со входом и строка состояния — куда файл идёт сейчас.
    private var syncPlaceRow: Button? = null
    private var syncAccountRow: Button? = null
    private var syncStateRow: TextView? = null
    private var syncLastRow: TextView? = null
    // 0.4.86 (msg7020): строка «Синхронизация» в «Библиотеке» — открывает
    // подраздел (весь блок переехал туда).
    private var syncGroupRow: Button? = null
    private var booksBox: SwitchCompat? = null
    private var booksRow: Button? = null
    private var booksPlanRequest = 0
    private var updatingBooksBox = false
    // #57: галочка «Бесшовная передача» — при альтернативном способе озвучки
    // становится недоступной (она в этом режиме не работает).
    // #70 (msg5503/5511): движок, язык и голос — три строки-значения вместо одной
    // кнопки «Голос и движок» с визардом и плоским списком всех голосов движка.
    // #75 (msg5618): строки больше не свои — их держит общий набор VoicePicker,
    // тот же самый, что в панели читалки: один код, один вид, одни списки.
    private var voicePicker: VoicePicker? = null
    private var backupAutoRow: Button? = null
    // msg4895: строка «Разобранный текст» — занято из потолка (BookCache).
    private var cacheRow: Button? = null
    // msg5730: строка «Размер текста» — общая ручка размера для всего приложения.
    // 30.10.2026: строки нет. Вместо неё — ПОЛЗУНОК «Размер шрифта книги»
    // ([addFontSlider]): одно число ([BookFont]) на текст книги, то же самое, что
    // меняет щипок на странице. Строки окон продолжают слушаться системного
    // размера шрифта Android.
    // 30.09.2026: списка галочек «что видно на экране книги» (readerUiBoxes) и
    // набора «что оставить на простом экране» (SIMPLE_KEEP) больше нет — вместе
    // со строками «простой экран» они стали не нужны: набор собирается галочками
    // в подразделе «Что показывать в книге».

    // 30.10.2026: строки раздела «Внешний вид» — какого цвета подсветка читаемой
    // фразы ([SelColor]) и какого цвета нижний ряд кнопок на экране книги
    // ([BtnColor]). Обе — выбор из готовых вариантов, обе применяются сразу.
    private var selColorRow: Button? = null
    private var btnColorRow: Button? = null
    // 12.11.2026: что писать в строке места ([PlaceLine]) — «Глава и
    // предложение» / «Только глава». Живёт в подразделе «Что показывать в книге».
    private var placeLineRow: Button? = null
    // Открытый раздел (null = экран списка групп).
    private var group: Group? = null

    private var subsection: Subsection? = null

    /** Был ли включён опытный режим, когда строился нынешний список корня.
     *  null — список ещё не строился. Нужно, чтобы при возврате из окна
     *  «О программе» (там режим включают семью нажатиями) корень перестроился и
     *  строки «Опытные» появились сразу (см. [resume]). */
    private var expertListed: Boolean? = null

    // Пункты конструктора экрана чтения (#58) — порядок показа в разделе.
    // Третье значение — включено ли по умолчанию (08.12.2026: «прочитано/
    // осталось» ушло с экрана в окно «Книга и место», галочка осталась).
    private val readerUi: List<Triple<Int, String, Boolean>> = listOf(
        // 11.12.2026 (просьба Сержа: «как аудиокнига — без текста на экране»):
        // первой строкой, потому что это решение обо всём экране, а не об
        // отдельной кнопке. Снято — вместо ленты предложений строка о месте
        // чтения, остальное (шапка, ползунок, нижний ряд) не меняется.
        Triple(R.string.ui_text_title, MainActivity.KEY_UI_TEXT, true),
        Triple(R.string.ui_play_title, MainActivity.KEY_UI_PLAY, true),
        Triple(R.string.ui_voice_title, MainActivity.KEY_UI_VOICE, true),
        Triple(R.string.ui_slider_title, MainActivity.KEY_UI_SLIDER, true),
        Triple(R.string.ui_position_title, MainActivity.KEY_UI_POSITION, true),
        Triple(R.string.ui_stats_title, MainActivity.KEY_UI_STATS, false),
        Triple(R.string.ui_toc_title, MainActivity.KEY_UI_TOC, true),
        Triple(R.string.ui_bookmark_title, MainActivity.KEY_UI_BOOKMARK, true),
        Triple(R.string.ui_speed_title, MainActivity.KEY_UI_SPEED, true),
        Triple(R.string.ui_search_title, MainActivity.KEY_UI_SEARCH, true),
        // 20.12.2026 (просьба Сержа): строки «Кнопка „Ещё“» здесь больше нет — кнопка
        // видна всегда. Через неё идут «Действия» диктора, словарь и «Отправить лог»,
        // и спрятать их значило отрезать человеку дорогу к настройкам без возврата.
    )

    /** Смена папки с книгами — SAF-дерево выбирает хост (у страницы нет своего
     *  Activity): зовём act.openTreePicker. */
    private fun openFolderPicker() = act.pick(SettingsPicker.BOOK_FOLDER)

    // ——— Дополнительные папки для сканирования (20.11.2026, просьба Сержа) ———

    /** Список «сверху вниз» без посредников: первой строкой «Добавить папку…»,
     *  дальше сами папки; касание папки — спросить и убрать. Отдельного экрана
     *  ради трёх строк не заводим: этот диалог диктор читает целиком. */
    private fun openScanFoldersDialog() {
        val folders = ScanFolders.list(act)
        val labels = ArrayList<String>()
        labels.add(getString(R.string.scan_folders_add))
        for (p in folders) labels.add(ScanFolders.name(p))
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.scan_folders_title)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) addScanFolder() else confirmRemoveScanFolder(folders[which - 1])
            }
            // 24.12.2026, пункт 20 отчёта по настройкам: у этого окна кнопки
            // «Закрыть» не было вовсе, и выйти из него можно было только «Назад» —
            // в списке из одного пункта («Добавить папку…») человек не слышал, чем
            // ещё оно закрывается. Тот же способ, что у остальных списков настроек.
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Добавление — обычным системным выбором папки, но в списке держим ПУТЬ на
     *  диске: дополнительные папки читаются файлами (как «скан по диску» главной),
     *  поэтому без «Доступа ко всем файлам» они бессмысленны — сначала туда. */
    private fun addScanFolder() {
        if (!AllFiles.granted(act)) {
            AllFiles.ask(act, getString(R.string.scan_folders_need_access))
            return
        }
        act.pick(SettingsPicker.SCAN_FOLDER)
    }

    private fun onScanFolderPicked(uri: Uri) {
        val dir = runCatching { AllFiles.resolveDir(act, uri) }.getOrNull()
        if (dir == null) {
            toast(getString(R.string.scan_folders_not_disk))
            return
        }
        val path = runCatching { dir.canonicalPath }.getOrNull() ?: dir.path
        val main = runCatching {
            BookDelete.treeResolver(act)?.dir?.let { File(it.path).canonicalPath }
        }.getOrNull()
        if (path == main) {
            toast(getString(R.string.scan_folders_is_main))
            return
        }
        if (!ScanFolders.add(act, path)) {
            toast(getString(R.string.scan_folders_dup))
        } else {
            toast(getString(R.string.scan_folders_added, ScanFolders.name(path)))
        }
        refreshRows()
    }

    private fun confirmRemoveScanFolder(path: String) {
        MaterialAlertDialogBuilder(act)
            .setTitle(ScanFolders.name(path))
            .setMessage(getString(R.string.scan_folders_remove_msg, ScanFolders.name(path)))
            .setPositiveButton(R.string.scan_folders_remove_ok) { _, _ ->
                ScanFolders.remove(act, path)
                toast(getString(R.string.scan_folders_removed))
                refreshRows()
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    internal fun onPickerResult(picker: SettingsPicker, uri: Uri) {
        when (picker) {
            SettingsPicker.BOOK_FOLDER -> onFolderPicked(uri)
            SettingsPicker.SCAN_FOLDER -> onScanFolderPicked(uri)
            SettingsPicker.BACKUP_FOLDER -> onBackupDirPicked(uri)
            SettingsPicker.SYNC_FOLDER -> onSyncDirPicked(uri)
            SettingsPicker.BACKUP_FILE -> onBackupFilePicked(uri)
            SettingsPicker.SYNC_FILE -> importSyncFile(uri)
        }
    }

    internal fun onCallPermissionResult(granted: Boolean, rewind: String) {
        if (granted) {
            prefs.edit {
                putString(MainActivity.KEY_AFTER_CALL, MainActivity.AFTER_CALL_CONTINUE)
                putString(MainActivity.KEY_AFTER_CALL_REWIND, rewind)
            }
            toast(getString(R.string.after_call_continue))
        } else {
            toast(getString(R.string.after_call_perm_denied))
        }
        refreshRows()
    }

    fun build(container: ViewGroup) {
        binding = ActivitySettingsBinding.inflate(act.layoutInflater)
        binding.tvTitle.markAccessibilityHeading()
        container.addView(binding.root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        binding.btnMore.setOnClickListener { showSettingsMoreMenu() }

        // msg1712/1718: шапка как в FBReader — кнопка «Назад» слева от заголовка
        // (в Настройках — по желанию Сергея, как в Каталоге). Работает как
        // системный «назад»: внутри раздела — на уровень выше (список групп),
        // в корне — закрывает окно на полку (suppress авто-открытия ставит
        // rootBack/onDestroy окна, фикс 0.3.75).
        binding.btnBack.setOnClickListener { onBackKey() }
        buildContent()
    }

    /** Обновляем значения после возвращения из другого окна, сохраняя фокус. */
    fun resume() {
        // Экспериментальный режим включают в другом окне (семь нажатий в
        // «О программе»), а нынешний список построен по прежнему состоянию —
        // тогда раздела «Экспериментальные настройки» в нём нет: Серж 06.10.2026
        // включил режим и не нашёл строк. Перестраиваем корень, если состояние
        // поменялось.
        val expertNow = ExpertPrefs.isOn(act)
        if (group == null && expertListed != null && expertListed != expertNow) {
            Diag.log(act, "ui", "экспериментальные настройки: состояние изменилось — перестраиваю список")
            showMenu(noFocus = true)
        }
        // Возврат из браузера после входа в Яндекс (msg6114): строка «Яндекс.Диск»
        // обязана показать новое состояние сразу, а не после перезахода в раздел.
        when (group) {
            null -> {
                bgRow?.text = valueLine(getString(R.string.sleep_title), bgHint())
                dictRootRow?.text = valueLine(getString(R.string.dict_title), dictRootHint())
            }
            Group.LIBRARY, Group.READING -> refreshRows()
            Group.VOICE -> voicePicker?.refresh()
            else -> Unit
        }
    }

    /** «Назад» на странице настроек: внутри раздела — список групп; в корне —
     *  закрывает окно — возврат на полку/в читалку (редизайн msg1676+: Настройки
     *  — окно поверх, не вкладка). Свежий вход всегда открывает корневое меню
     *  разделов (раздел прошлого раза не держим). */
    fun onBackKey(): Boolean {
        // msg2233/2239: «назад» из раздела якобы выкидывает сразу на полку. По коду
        // внутри раздела (group != null) он обязан вернуть список групп; на полку
        // уводит только rootBack из КОРНЯ. Здесь пишем точную ветку + время, чтобы
        // по логу понять: был ли group==null (состояние сбито) или пришло ДВА
        // back-события (две строки подряд с интервалом <0.5с).
        // msg2527: третий уровень — подраздел «Кнопки и жесты» внутри «Управления»:
        // «назад» из него возвращает в список «Управления» (group снова START), а не в корень.
        // 0.4.86 (msg7020): такие же подразделы «Резервные копии» и «Синхронизация»
        // внутри «Библиотеки» — «назад» из них возвращает в «Библиотеку».
        Diag.log(act, "nav", "Настройки: «назад», " + when {
            subsection != null -> "в подразделе ${subsection?.name}"
            group == null -> "В КОРНЕ (список разделов)"
            else -> "в разделе ${group!!.name}"
        })
        val fromSubsection = subsection
        subsection = null
        if (fromSubsection == Subsection.BACKUP || fromSubsection == Subsection.SYNC) {
            // 0.4.86 (msg7020): из подраздела — назад в «Библиотеку», фокусом на
            // ту строку, из которой вошли. openGroup здесь не зовём: он объявил бы
            // заголовок «Библиотека» ещё раз.
            forgetSubRows()
            screenTitle(getString(Group.LIBRARY.titleRes))
            content().removeAllViews()
            buildLibraryGroup()
            refreshRows()
            scrollTop()
            val row = if (fromSubsection == Subsection.BACKUP) backupGroupRow else syncGroupRow
            row?.let { TabNav.refocusAfterRebuild(binding.content, it) }
        } else if (fromSubsection == Subsection.SHOW || fromSubsection == Subsection.BARS) {
            // 0.4.86 (msg7026): назад из «Что показывать» — в «Экран книги»,
            // фокусом на строку подраздела. С 20.12.2026 так же возвращается и
            // подраздел «Системные кнопки», только фокус садится на свою строку.
            forgetSubRows()
            screenTitle(getString(Group.READER.titleRes))
            content().removeAllViews()
            buildReaderGroup()
            refreshRows()
            scrollTop()
            val row = if (fromSubsection == Subsection.SHOW) showGroupRow else readerBarsRow
            row?.let { TabNav.refocusAfterRebuild(binding.content, it) }
        } else if (group != null) {
            showMenu(group)
        } else {
            act.rootBack()
        }
        return true
    }

    // ---------------- Меню «⋮» в шапке (msg1474) ----------------

    /** «⋮ Ещё» окна Настроек: «Библиотека» (прыжок на полку-дом, редизайн
     *  msg1676+) и «Выход из приложения» (глобальный, из любого места —
     *  msg1278; выход — всегда последним). */
    private fun showSettingsMoreMenu() {
        MaterialAlertDialogBuilder(act)
            .setItems(arrayOf(
                getString(R.string.go_library),  // домой: закрыть окно до полки.
                getString(R.string.app_exit),
            )) { _, which ->
                when (which) {
                    0 -> act.rootBack()  // полка под окном раскроется; suppress авто-открытия ставит onDestroy окна.
                    1 -> TabNav.exitApp(act)
                }
            }
            .show()  // msg1687: без «Закрыть» — меню гасит системный «назад».
    }

    // ---------------- Построение экрана ----------------

    private fun buildContent() {
        // msg1652 (0.3.69): первый показ фокус из build НЕ дёргает — фокус
        // ставит resume() по факту показа. Раньше здесь (showMenu → focusFirst,
        // +350 мс) и в arrive (requestFocus, +550 мс) срабатывали два
        // конкурирующих переноса, и TalkBack «читал первую настройку → молча
        // возвращался на вкладку».
        showMenu(noFocus = true)
    }

    /** Имя экрана настроек: заголовок в шапке плюс имя окна и панели для диктора
     *  (28.09.2026, по документации Android). Диктор объявляет имя панели сам,
     *  когда панель меняется, — поэтому имя обязаны менять ВСЕ переходы между
     *  экранами настроек. Раньше менял только вход в раздел, и обратный выход
     *  («назад» из раздела или подраздела) звучал молча — жалоба Сержа. */
    private fun screenTitle(text: String) {
        binding.tvTitle.text = text
        act.setTitle(text)
    }

    /** Главный экран настроек: список разделов (0.3.32). [focusGroup] — раздел,
     *  из которого вернулись «назад»: фокус встаёт на его строку (msg1468);
     *  null — обычный вход. [noFocus] — контент строится без переноса фокуса
     *  (первый показ: фокус ставит resume(), msg1652). */
    private fun showMenu(focusGroup: Group? = null, noFocus: Boolean = false) {
        group = null
        subsection = null
        shutdownSample()
        voicePicker = null
        forgetSubRows()
        screenTitle(getString(R.string.settings_title))
        content().removeAllViews()
        // Разделы идут по порядку Group.values(), а скрытый «Экспериментальные
        // настройки» показываем только при включённом режиме (06.10.2026):
        // обычному человеку его в корне не видно вовсе.
        Group.values().forEach { g ->
            if (g != Group.EXPERIMENTAL || ExpertPrefs.isOn(act)) addGroupButton(g)
        }
        // 20.12.2026 (просьба Сержа): строки «Не засыпать» и «Словарь
        // произношения» ушли из корня в «Разное» — корень должен быть списком
        // разделов, а не смешанным списком разделов и отдельных настроек.
        // msg3921: группа обсуждения — отдельной строкой корня, в один шаг от
        // входа в настройки. Раньше вход был кнопкой внутри «О программы»
        // (msg3903); вынесен сюда по просьбе Сергея — до группы надо было
        // долистать всю справку. Строка с подсказкой, как разделы, чтобы
        // скринридер читал корень одним ритмом.
        addMenuRow(getString(R.string.settings_chat), getString(R.string.settings_chat_hint)) {
            AuthorContact.open(act)
        }
        // msg3907: «О программе» — тоже последней строкой корня, а не в «Разном»
        // (msg3061): справке место рядом с разделами.
        addMenuRow(getString(R.string.about_title), getString(R.string.settings_about_hint)) {
            startActivity(Intent(act, AboutWindowActivity::class.java))
        }
        // Экспериментальные настройки (06.10.2026) из корня убраны в свой раздел
        // ([Group.EXPERIMENTAL], см. [buildExperimentalGroup]): Серж попросил
        // «сложить все мои опытные настройки в папку». Режим по-прежнему
        // включается семью нажатиями по строке версии в «О программе».
        expertListed = ExpertPrefs.isOn(act)
        scrollTop()
        if (focusGroup != null) {
            focusGroupButton(focusGroup)
        } else if (!noFocus) {
            focusFirst()
        }
    }

    /** Раздел «Экспериментальные настройки» (06.10.2026). Складываем сюда всё,
     *  что нужно владельцу и интересующимся, а не всем: глубина заготовок впрок,
     *  «по одной фразе», проба движка, сброс пометок движка и выключение самого
     *  режима. Раздел в корне видно только при включённом режиме ([ExpertPrefs]),
     *  включается он семью нажатиями по строке версии в «О программе».
     *
     *  Имена строк — БЕЗ слова «Экспериментальные» (07.10.2026, жалоба Сержа:
     *  «в них захожу, и перед каждой настройкой синтезатор пишет „Экспериментальная
     *  такая-то, Экспериментальная такая-то“»). Прежняя просьба 06.10.2026
     *  («чтобы они так и назывались») выполнена иначе: слово теперь стоит ОДИН раз —
     *  в названии самой папки в корне настроек ([Group.EXPERIMENTAL]) и в заголовке
     *  раздела, а строки внутри называются коротко. НЕ возвращать приставку. */
    private fun buildExperimentalGroup() {
        // 24.10.2026, вечер: строка-ответ «Каким способом читаю» вернулась СЮДА из
        // подраздела «Альтернативное чтение» (просьба Сержа: «эту настройку надо
        // занести в скрытые эту строчку»). Стоит первой: это ответ на вопрос «что
        // вообще происходит», и читать его удобно сразу при входе в раздел.
        // Касание читает вслух весь разбор, вторая строка — короткий ответ
        // ([ReadingMode.short]); текст пишет [refreshRows].
        altModeRow = addValueButton { speakReadingMode() }
        // 29.10.2026: папки «Движки» больше нет. Просьба Сержа: «убрать
        // автоматический режим, оставить только по умолчанию и файлами» — способ
        // чтения теперь выбирается РУКАМИ на пару «движок + голос» в наборе
        // «Голос» ([ReadWay]), а профиль на каждый движок стал вторым ответом на
        // тот же вопрос. Здесь остался только ответ вслух «каким способом читаю».
        // Две строки-значения выбираются ДИАЛОГОМ, как во всех остальных
        // настройках (Серж 06.10.2026: «лучше всего, чтобы значение выбиралось
        // как-то диалогом, окошком поверх — короче, как у нас во всех настройках»).
        // Прежде значение листалось касанием по кругу, и после этого приходилось
        // перестраивать раздел целиком — фокус диктора улетал.
        experimentDepthRow = addValueButton { pickPrefetch() }
        experimentOneRow = addValueButton { pickOnePhrase() }
        // 24.10.2026: строку «Срок ожидания сетевого голоса» Серж велел убрать
        // («Да строка убираем»): за дверью её никто не найдёт, а польза
        // сомнительная. Поведение осталось КАК ПО ТАБЛИЦЕ (значение 0 в
        // [MainActivity.KEY_NET_TIMEOUT], см. SpeechPlayer.netTimeout) — то есть
        // ровно как было всегда: прогрев 10 с и холодный старт 9 с у сетевого
        // голоса. Код срока жив, чтобы не переделывать, если понадобится снова.
        // 24.10.2026: повторы запроса (как «Retry count, if error downloading» у
        // @Voice) и «сетевые голоса только по Wi-Fi». Обе — за дверью: обычному
        // человеку они не нужны, а Серж просил «не плодить настройки».
        netRetriesRow = addValueButton { pickNetRetries() }
        addCheck(
            R.string.net_wifi_only_title, MainActivity.KEY_NET_WIFI_ONLY, false,
        ) {
            // Правило читается при применении голоса (ReaderEngine.voiceForNow),
            // поэтому включение действует со следующего перехода по книге.
            Diag.log(act, "voice", "«только по Wi-Fi»: правило переключено")
        }
        // 08.10.2026: строку «Прежний порядок чтения» убрали вместе с прежним
        // путём — новый порядок по единицам речи отстоялся на живом чтении
        // (Серж читал час с лишним, журнал чистый). Два порядка одновременно и
        // были причиной, по которой жалобы на порядок возвращались.
        // 06.10.2026: проба движка — говорит вслух, применяет ли движок наш темп.
        // 07.10.2026: проба расширена — отвечает ли, даёт ли файлы, применяет ли
        // скорость и успевает ли писать быстрее, чем фразы звучат (см. [EngineProbe]).
        addMenuRow(
            "Проверить движок",
            "проверю движок контрольной фразой: отвечает ли, даёт ли файлы, " +
                "слушается ли нашей скорости, не рвётся ли стык. Он может заговорить " +
                "вслух — так и надо. Делать, когда чтение стоит",
        ) {
            runEngineProbe()
        }
        addMenuRow(
            "Забыть пометки движка",            "движок снова считается обычным — ни «медленный», ни «файлов не отдаёт»",
        ) {
            val wasDirect = ReaderEngine.player?.directWhy != null
            ExpertPrefs.clearMarks(act)
            Diag.log(act, "ui", "экспериментальные: пометки движка стёрты вручную")
            // Строка «каким способом читаю» переписывается на месте: пометки
            // стёрты, и ответ изменился.
            refreshRows()
            binding.tvTitle.showStatus(
                if (wasDirect) {
                    // Живой плеер держит решение до нового запуска чтения: не
                    // обещаем, что способ сменится сейчас же.
                    "Пометки движка стёрты. Сейчас читаю по-прежнему альтернативным — " +
                        "обычным станет со следующего запуска чтения, если снята галочка " +
                        "альтернативного способа"
                } else {
                    "Пометки движка стёрты"
                }
            )
        }
        // 29.10.2026: проверки «сломанный движок» и «движок отказывается» убраны —
        // просьба Сержа («синтезатор сломанный вот это вот убрать тоже можно»).
        // Это были прививки 24.10.2026: они заставляли наш плеер молчать или
        // отвечать отказом за движок, чтобы проверить защиту. Защита осталась,
        // прививок больше нет.
        // 09.10.2026, просьба Сержа: разбор PDF стал умнее (разрядка склеивается
        // по зазорам, страница читается по колонкам, колонтитулы убираются), и на
        // каждую правку — своя галочка. Снял галочку — книга разберётся заново и
        // останется как до правки; это же и способ проверить, не наша ли чистка
        // съела нужное.
        addCheck(
            R.string.experiment_pdf_headers, ExpertPrefs.KEY_PDF_HEADERS, true,
            R.string.experiment_pdf_headers_hint,
        ) { pdfCleanChanged(it, "Чистка колонтитулов") }
        addCheck(
            R.string.experiment_pdf_spacing, ExpertPrefs.KEY_PDF_SPACING, true,
            R.string.experiment_pdf_spacing_hint,
        ) { pdfCleanChanged(it, "Склейка разрядки") }
        addCheck(
            R.string.experiment_pdf_columns, ExpertPrefs.KEY_PDF_COLUMNS, true,
            R.string.experiment_pdf_columns_hint,
        ) { pdfCleanChanged(it, "Чтение по колонкам") }
        // 16.10.2026 (сборка 263x): главы PDF по кеглю. Снял галочку — книга
        // снова делится по страницам, как было до 263x: это и есть откат, если
        // правило где-то найдёт «главу» там, где её нет.
        addCheck(
            R.string.experiment_pdf_headings, ExpertPrefs.KEY_PDF_HEADINGS, true,
            R.string.experiment_pdf_headings_hint,
        ) { pdfCleanChanged(it, "Главы по кеглю") }
        // 15.10.2026: три галочки разбора книги — тем же приёмом, что чистки PDF
        // выше, и по той же причине: снял галочку — книга разберётся заново и
        // останется как до правки; это и способ проверить, не наша ли чистка
        // съела нужное. Кэш разбора сам станет негодным по отпечатку настроек,
        // поэтому в колбэке ничего, кроме журнала и слов вслух, не делаем.
        addCheck(
            R.string.experiment_parse_junk, ParsePrefs.KEY_JUNK, true,
            R.string.experiment_parse_junk_hint,
        ) { parseCleanChanged(it, "Чистка мусора") }
        addCheck(
            R.string.experiment_parse_merge, ParsePrefs.KEY_MERGE, true,
            R.string.experiment_parse_merge_hint,
        ) { parseCleanChanged(it, "Склейка разрывов") }
        addCheck(
            R.string.experiment_parse_headings, ParsePrefs.KEY_HEADINGS, true,
            R.string.experiment_parse_headings_hint,
        ) { parseCleanChanged(it, "Разметка заголовков") }
        addMenuRow(
            "Выключить экспериментальные настройки",
            "раздел исчезнет из настроек; включить снова — семь нажатий по строке " +
                "версии в окне «О программе»",
        ) {
            ExpertPrefs.setOn(act, false)
            Diag.log(act, "ui", "экспериментальные настройки: выключены из настроек")
            showMenu()
            binding.tvTitle.showStatus("Экспериментальные настройки выключены")
        }
    }

    /** Переключили галочку разбора PDF: обновляем набор чисток ([PdfParser.options]),
     *  пишем в журнал и говорим вслух, что книга разберётся заново. Иначе выглядит,
     *  будто галочка не работает: текст книги берётся из кэша разбора
     *  (09.10.2026). */
    private fun pdfCleanChanged(on: Boolean, what: String) {
        PdfParser.options = ExpertPrefs.pdfOptions(act)
        Diag.log(
            act,
            "ui",
            "экспериментальные: чистка PDF «$what» — ${if (on) "включена" else "выключена"}",
        )
        binding.tvTitle.showStatus(
            "$what: ${if (on) "включено" else "выключено"}. " +
                "Книга разберётся заново при следующем открытии"
        )
    }

    /** Переключили галочку разбора книги: пишем в журнал и говорим вслух, что
     *  книги разберутся заново. Больше ничего и не нужно: кэш разбора сверяет
     *  отпечаток настроек и сам станет негодным ([ParsePrefs.stamp]), а
     *  применять что-либо в движке тут нечего — разбор идёт при открытии книги
     *  (15.10.2026). */
    private fun parseCleanChanged(on: Boolean, what: String) {
        Diag.log(
            act,
            "ui",
            "экспериментальные: разбор «$what» — ${if (on) "включен" else "выключен"}",
        )
        binding.tvTitle.showStatus(
            "$what: ${if (on) "включено" else "выключено"}. " +
                "Книги разберутся заново при следующем открытии"
        )
    }

    /** Сколько фраз держать готовыми впрок ([ExpertPrefs.prefetch]).
     *  07.10.2026: запас считается ещё и знаками, поэтому и в диалоге, и в строке
     *  называем оба числа — иначе «5 заготовок» ничего не говорит о запасе. */
    private fun pickPrefetch() {
        val cur = ExpertPrefs.prefetch(act)
        val values = (1..6).toList()
        val labels = values.map {
            "$it — около ${ExpertPrefs.prefetchChars(it)} знаков впереди"
        }.toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle("Заготовок впрок")
            .setSingleChoiceItems(labels, values.indexOf(cur)) { d, which ->
                val next = values[which]
                ExpertPrefs.setPrefetch(act, next)
                Diag.log(act, "ui", "экспериментальные: заготовок впрок теперь $next")
                d.dismiss()
                // Строку переписываем на месте, раздел не пересобираем: фокус
                // диктора остаётся на этой же строке.
                refreshRows()
                binding.tvTitle.showStatus(
                    "Заготовок впрок: $next, это около ${ExpertPrefs.prefetchChars(next)} знаков впереди"
                )
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Отдавать ли движку по одной фразе ([ExpertPrefs.onePhrase]). */
    private fun pickOnePhrase() {
        val cur = ExpertPrefs.onePhrase(act)
        val labels = arrayOf(
            getString(R.string.experiment_one_auto),
            getString(R.string.experiment_one_always),
            getString(R.string.experiment_one_never),
        )
        val values = intArrayOf(ExpertPrefs.ONE_AUTO, ExpertPrefs.ONE_ALWAYS, ExpertPrefs.ONE_NEVER)
        MaterialAlertDialogBuilder(act)
            .setTitle("По одной фразе")
            .setSingleChoiceItems(labels, values.indexOf(cur)) { d, which ->
                val next = values[which]
                ExpertPrefs.setOnePhrase(act, next)
                Diag.log(act, "ui", "экспериментальные: по одной фразе — ${onePhraseLabel(next)}")
                d.dismiss()
                refreshRows()
                binding.tvTitle.showStatus("По одной фразе: ${onePhraseLabel(next)}")
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Каким способом читаю и почему — сказать вслух (просьба Сержа 06.10.2026).
     *  По одной галочке «Альтернативный способ чтения» этого не видно: прямой
     *  режим включается и сам, когда движок не отдаёт файлы ([ReadingMode]). */
    private fun speakReadingMode() {
        val text = ReadingMode.long(act)
        Diag.log(act, "ui", "экспериментальные: каким способом читаю — $text")
        binding.tvTitle.showStatus(text)
    }

    /** Как называется положение ручки «по одной фразе» ([ExpertPrefs.onePhrase]). */
    private fun onePhraseLabel(v: Int): String = when (v) {
        ExpertPrefs.ONE_ALWAYS -> "всегда"
        ExpertPrefs.ONE_NEVER -> "никогда"
        else -> "авто"
    }

    /** Проба движка ([EngineProbe]): применяет ли он нашу скорость. Из окна
     *  настроек, когда чтение стоит: во время чтения проба бессмысленна и мешает
     *  ему (свой экземпляр синтезатора заберёт звук у живого плеера). */
    private fun runEngineProbe() {
        if (ReaderEngine.player?.sounding == true) {
            Diag.log(act, "ui", "опытные: проба движка не запущена — идёт чтение")
            binding.tvTitle.showStatus("Сначала останови чтение")
            return
        }
        val pkg = prefs.getString(MainActivity.KEY_ENGINE, null)
        Diag.log(act, "ui", "опытные: проба движка ${pkg ?: "системный"}")
        binding.tvTitle.showStatus(
            "Проверяю движок: файлы, скорость, стык. Это займёт полминуты. " +
                "Он может заговорить вслух — так и надо."
        )
        EngineProbe(act, pkg).start { text ->
            Diag.log(act, "ui", "опытные: проба движка — $text")
            binding.tvTitle.showStatus(text)
        }
    }

    /** Открыть раздел: заголовок сверху, ниже — только его настройки. После
     *  открытия Сергей должен СЛЫШАТЬ название раздела (msg2314): раньше здесь
     *  стоял focusFirst — перенос на первый пункт (флажок), и TalkBack озвучивал
     *  его, а заголовок «Чтение» молчал, хотя реальный фокус садился на него
     *  (лог 0.4.7: «перенос на Озвучивать …» → «ИТОГ: tvTitle|Чтение»). Перенос
     *  на первый пункт убран; заголовок объявляем голосом — как сводку ленты в
     *  каталоге (announceFeed, msg1573). Фокус не тащим: он и так на заголовке. */
    private fun openGroup(g: Group, announce: Boolean = true) {
        // Свежий вход в раздел всегда показывает его список, а не подраздел
        // (msg2527): состояние подраздела живёт только между openControlsSub()
        // и возвратом «назад» внутри «Управления». 0.4.86 (msg7020): то же для
        // подразделов «Резервные копии» и «Синхронизация».
        subsection = null
        forgetSubRows()
        group = g
        // Имя панели — имя раздела: диктор объявляет его, когда панель меняется
        // (28.09.2026, по документации). Свой announce ниже оставлен как запасной:
        // если диктор панельные имена не читает, название раздела всё равно звучит.
        screenTitle(getString(g.titleRes))
        content().removeAllViews()
        when (g) {
            Group.VOICE -> buildVoiceGroup()
            Group.READING -> buildReadingGroup()
            Group.APPEARANCE -> buildAppearanceGroup()
            Group.READER -> buildReaderGroup()
            Group.START -> buildStartGroup()
            Group.LIBRARY -> buildLibraryGroup()
            Group.DIAG -> buildDiagGroup()
            Group.EXPERIMENTAL -> buildExperimentalGroup()
        }
        refreshRows()
        scrollTop()
        if (announce) binding.tvTitle.showStatus(getString(g.titleRes))
    }

    private fun buildVoiceGroup() {
        // «Голос» (msg721 + msg1102): только параметры звука. Тон — сюда же
        // (msg1096: «пропал ползунок тона»).
        //
        // #75 (msg5610/5614/5618): движок / язык / голос — общий с читалкой
        // набор VoicePicker. Сергей упёрся в то, что в двух местах это выглядело
        // по-разному: в панели читалки строки объявлялись «кнопкой», тут —
        // обычным текстом, а «Прослушать» значило разное (запуск чтения против
        // пробы голоса). Теперь это буквально один код: строки-значения читаются
        // как текст и там, и тут, списки и подписи одни и те же.
        // msg5632/msg5640: первая строка набора одна на оба места, а работа у
        // неё разная. С книгой — «Читать/Пауза»; без книги (здесь) — она же
        // «Прослушать»: говорит образец фразы выбранным голосом, скоростью и
        // тоном. Иначе, крутя голос в Настройках, не слышно, что выбрал.
        val picker = VoicePicker(act, prefs, pickerHost)
        voicePicker = picker
        picker.build(content())

        addRateSlider(
            MainActivity.KEY_SPEED, R.string.speed_value, "Скорость", RateSteps.SPEED,
            stepOf = RateSteps::speedSwipeStep,
        ) {
            MainActivity.active?.player?.speed = it
        }
        addRateSlider(MainActivity.KEY_PITCH, R.string.tone_value, "Тон", RateSteps.PITCH) {
            MainActivity.active?.player?.pitch = it
        }
        // Громкость чтения (0..100%) — общий KEY_VOLUME (тот же, что был в окне «Голос и речь»).
        addVolumeSlider()
        // 29.10.2026: переключатели «как читать» — после ползунков (просьба Сержа).
        content().addView(picker.wayBlock())
        // «По ролям» с галочкой рядом — там же, где у панели читалки: внизу
        // набора, перед строкой словаря (просьба Сержа 29.09.2026).
        content().addView(picker.replyBlock())

        // 12.12.2026, просьба Сержа: «к словарю ставим одну дверь». В настройках
        // строка словаря осталась ОДНА — в корне ([dictRootRow]); из раздела
        // «Голос» дубль убран. Вторая (и последняя) дверь живёт там, где её и
        // ждут, — внизу панели «Голос» из книги (VoicePicker.dictRow): неверно
        // прочитанное слово слышно во время чтения, править его там же.
        // Третьей двери не заводить.
    }

    /** Что набор спрашивает у Настроек (msg5618). Здесь всё пишется в общие
     *  настройки сразу, в момент выбора: книги, за которой можно было бы
     *  запомнить голос отдельно, в этом окне нет. */
    private val pickerHost = object : VoicePicker.Host {
        override fun withPlayer(titleRes: Int, onReady: (SpeechPlayer, Boolean) -> Unit) =
            withVoiceEngine(titleRes, onReady)

        /** Окно «Чтение по ролям» — то же, что открывает читалка: настройка
         *  одна, дверей две (26.09.2026). */
        override fun openReplyWindow() {
            act.startActivity(Intent(act, ReplyVoiceActivity::class.java))
        }

        /** Галочка «Чтение по ролям» в наборе голоса (29.09.2026). Настройка
         *  одна на читалку и Настройки, поэтому сразу отдаём её живому плееру,
         *  если книга открыта. */
        override fun replyToggled(on: Boolean) {
            MainActivity.active?.player?.setReplyVoice(
                on,
                prefs.getString(MainActivity.KEY_REPLY_ENGINE, null),
                prefs.getString(MainActivity.KEY_REPLY_VOICE, null),
            )
            ReaderEngine.restartAfterSwitch()
        }

        override fun playerOrNull(): SpeechPlayer? = settingsPlayer()

        /** Книги тут нет: «Читать/Пауза» и «Запомнить для этой книги» — не про
         *  это окно. Живую книгу настраивают в панели читалки, там же и галочка. */
        override fun hasBook(): Boolean = false
        override fun isPlaying(): Boolean = false
        override fun togglePlay() = Unit
        override fun rememberChecked(): Boolean = false
        override fun rememberChanged(checked: Boolean) = Unit

        override fun currentVoice(): String? = prefs.getString(MainActivity.KEY_VOICE, null)

        override fun currentEngine(): String? = prefs.getString(MainActivity.KEY_ENGINE, null)

        override fun engineApplied(pkg: String) {
            prefs.edit { putString(MainActivity.KEY_ENGINE, pkg) }
            // Перечитку текущего предложения (msg5604) набор делает сам — уже
            // после того, как движок действительно сменился.
        }

        override fun voiceApplied(v: Voice, lang: String?) {
            prefs.edit {
                putString(MainActivity.KEY_VOICE, v.name)
                // 29.10.2026 (жалоба Сержа по скриншоту: «выбрал белорусский голос, а
                // в строке „Язык“ остался русский»). Раньше язык не переписывался,
                // если не совпадал с прежним выбором, и в настройках оставалась пара
                // «ru + белорусский голос» — язык строки и язык записи расходились с
                // тем, что человек слышит. Выбранный ГОЛОС конкретнее языка-фильтра,
                // поэтому его язык пишем всегда; [lang] из набора — тот же код.
                putString(MainActivity.KEY_VOICE_LANG, lang ?: VoicePick.codeOf(v))
            }
            settingsPlayer()?.selectVoice(v.name)
            // Проба голоса на текущей фразе книги — только в окне читалки
            // (19.10.2026); здесь звучит образец фразы, см. VoicePicker.playSample.
            //
            // 19.10.2026, жалоба тестера: «выбрали голос — книга пошла читаться
            // сама, вышли из выбора голосов, книга читается, а кнопка стоит
            // „Начать чтение“». Причина — вот эта строка: здесь стоял
            // restartAfterSwitch, а он ПЕРЕЧИТЫВАЕТ текущее предложение, если
            // книга открыта в фоне. Вместе с образцом фразы (он тогда шёл через
            // живого плеера книги) это давало запуск чтения из настроек и
            // расхождение признаков: звук идёт, а чтение считает себя стоящим.
            // ПРАВИЛО: НАСТРОЙКИ КНИГУ НЕ ЧИТАЮТ. Книга замолкает (пауза), звучит
            // образец голоса, а своё чтение человек запускает в читалке сам — уже
            // новым голосом.
            if (ReaderEngine.playing) ReaderEngine.pausePlayback(keepFocus = true)
            else ReaderEngine.dropVoiceSwitched()
        }

        override fun langApplied(code: String) {
            prefs.edit { putString(MainActivity.KEY_VOICE_LANG, code) }
        }

        override fun redraw() = refreshRows()

        // ——— Ручной способ чтения (29.10.2026) ———

        /** В Настройках книги нет: пара берётся из самих настроек — движок и
         *  голос, выбранные для чтения. */
        override fun readWay(): Int = ReadWay.of(
            act,
            prefs.getString(MainActivity.KEY_ENGINE, null),
            prefs.getString(MainActivity.KEY_VOICE, null),
        )

        override fun readWayChanged(way: Int) {
            val engine = prefs.getString(MainActivity.KEY_ENGINE, null)
            val voice = prefs.getString(MainActivity.KEY_VOICE, null)
            ReadWay.set(act, engine, voice, way)
            // Живой плеер книги (если она открыта в фоне) тоже переключаем —
            // настройка одна на всё приложение. Читать отсюда не начинаем:
            // правило «Настройки книгу не читают» (см. voiceApplied).
            MainActivity.active?.player?.applyForceMode()
            toast("Способ чтения: ${ReadWay.label(way)}")
            refreshRows()
        }

        override fun pauseKeepChanged(ms: Int) {
            MainActivity.active?.player?.pauseKeepMs = ms
            Diag.log(act, "tts", "пауза между предложениями: $ms мс (из настроек)")
        }
        override fun toast(msg: String) = this@SettingsActivity.toast(msg)
    }

    /** Уходим из Настроек — гасим плеер образца фразы (msg5640). Движок за
     *  собой держать незачем: следующий заход поднимет его снова. */
    fun shutdownSample() {
        voicePicker?.shutdownSample()
    }

    /** «Чтение» (msg721): когда начинать чтение и что озвучивать. Переехало из «Голоса».
     *  msg5711: 19 строк — простыня, поэтому раздел размечен заголовками по смыслу,
     *  как «Кнопки и жесты».
     *
     *  30.09.2026 (просьба Сержа: «сделать покомпактнее, чтобы было не так много
     *  всего»): было 22 строки, пять заголовков и три подсказки отдельными
     *  остановками — стало 12 строк и четыре заголовка. Что именно сделано:
     *  — пять галочек «читать сразу при переходе» собраны в одну строку-выбор с
     *    окном, а пункт «Настроить по отдельности» разворачивает их под строкой;
     *  — три галочки «останавливать чтение» (наушники, экран, экран вниз) — одна
     *    строка с окном из трёх галочек;
     *  — две галочки прокрутки — одна строка «что прокрутка делает», и видна она
     *    только когда прокрутка включена;
     *  — «Громкость тихого потока» видна только при включённом тихом потоке;
     *  — убраны галочки, которые ничего не решали: название главы теперь звучит
     *    всегда, о долгом открытии книга говорит всегда (Серж: «а зачем эта
     *    галочка вообще нужна, пускай всегда включена»);
     *  — подсказки альтернативного способа и тихого потока стали второй строкой
     *    своих галочек: раньше каждая была отдельной остановкой в списке;
     *  — «Продолжать чтение после прерывания другим плеером» переехала в
     *    «Прерывания»: она про вторжение извне, а не про начало книги.
     *  Порядок строк прежний, кроме «Паузы между фразами»: она ушла из «Начала
     *  книги» в звуковую группу — она про стык, а не про старт.
     *
     *  30.09.2026, дальше в тот же вечер: заголовки внутри раздела убраны
     *  (Серж: «дурацкая формулировка, вообще убирай», потом «заголовки убираем
     *  отсюда») — строки идут одним списком: старт, переходы, звук, прерывания,
     *  прокрутка. Заголовков в разделе нет вовсе. */
    private fun buildReadingGroup() {
        // 25.12.2026 (просьба Сержа): «Стартовый экран» первой строкой — он про
        // то, чем приложение открывается, а следующим пунктом стоит галочка
        // «Начинать чтение при открытии книги»: это одна цепочка старта.
        buildStartScreenRow()
        // msg2685: о долгом открытии книга говорит сама (30.09.2026 — всегда),
        // поэтому это сказано подсказкой в самой галочке, а не отдельной строкой.
        addCheck(
            R.string.auto_start_title, MainActivity.KEY_AUTO_START, true,
            hintRes = R.string.auto_start_hint,
        )
        // msg2093: «Отступать назад при старте» — начать на N предложений раньше
        // места остановки, чтобы вспомнить, что было. Выключено по умолчанию.
        startRewindRow = addValueButton { pickStartRewind() }
        // 20.12.2026 (просьба Сержа): галочка «Названия строк в тексте» убрана —
        // слова «Абзац» и «Разделитель» диктор говорит всегда (см. [KEY_LINE_NAMES]
        // в MainActivity: настройка больше не рулится).
        // Переходы (тап, оглавление, закладка, поиск, листание) — ОДНА галочка
        // вместо строки-выбора с четырьмя наборами и пятью скрытыми галочками
        // (просьба Сержа 20.12.2026: «странный подраздел, в нём дублируются
        // настройки»). Пишет все пять ключов разом, старый набор не теряется.
        addCheckMulti(
            R.string.jump_play_check, jumpPlayKeys, def = true,
            hintRes = R.string.jump_play_hint,
        )

        // 30.09.2026 (Серж: «„Звук и стыки“ — дурацкая формулировка, вообще
        // убирай»): заголовок убран, строки про звук идут сразу за строками
        // старта.
        // 24.10.2026: «Пауза между фразами» переехала в подраздел «Альтернативное
        // чтение»: она про обрезку тишины в файловом пути, а обычное чтение теперь
        // голосом движка, где режем не мы.
        // msg5254: галочки «Короткие паузы между предложениями» здесь больше нет
        // (Сергей: «давай уберём эту настройку») — склейка коротких фраз и
        // обрезка тишины по краям работают всегда, как раньше по умолчанию.
        // 29.10.2026: подраздела «Альтернативное чтение» больше НЕТ, и дверь в него
        // убрана. Способ чтения и пауза между предложениями теперь выбираются
        // руками на пару «движок + голос» в наборе «Голос» ([ReadWay]) — там же,
        // где выбирают голос, и без второй двери на тот же вопрос.
        // msg5067: тихий звуковой поток переехал сюда из окна «Не засыпать»
        // (Сергей искал его как звуковую настройку и не нашёл: окно про батарею).
        // Он тоже про звук на стыках: держит звуковой тракт открытым, чтобы он
        // не закрывался между фразами. (Бывшая пара — «Бесшовная передача» —
        // убрана в msg5955: про стык предложений галочек больше нет.) Ниже по
        // разделу уже другое: прокрутка, она про место, а не про голос.
        // 30.09.2026: подсказки у галочки нет — всё сказано в одной строке
        // (Серж: «можно всё в одной строчке, просто коротко»).
        addCheck(
            R.string.sleep_silent_title, MainActivity.KEY_SILENT_KEEPALIVE, false,
        ) { on ->
            KeepAwake.syncSilence()
            logSilence(on)
            // 30.09.2026: строка громкости относится только к включённому потоку —
            // включать её незачем, а раздел от неё только длиннее.
            silentLevelRow?.visibility = if (on) View.VISIBLE else View.GONE
        }
        // 30.09.2026: уровень тихого звука — по образцу @Voice Aloud Reader, где
        // у этой же настройки есть поле громкости. Нужен на случай гарнитуры,
        // которая и наш поток считает тишиной: человек поднимет сам, вместо того
        // чтобы гадать, почему галочка стоит, а начало фраз всё равно теряется.
        // Строка появляется только при включённом потоке: создаём её всегда, а
        // прячем невидимой — так галочка выше может показать её на месте, не
        // пересобирая раздел (пересборка сбросила бы фокус с этой же галочки).
        silentLevelRow = addValueButton { pickSilentLevel() }
        silentLevelRow?.visibility =
            if (prefs.getBoolean(MainActivity.KEY_SILENT_KEEPALIVE, false)) View.VISIBLE else View.GONE

        // msg5711: строки про прерывания — что делать, когда в чтение влезло
        // что-то извне: звонок или снятые наушники.
        // #98 «После звонка» (30.09.2026): одна строка со всеми случаями —
        // «Остановиться» и четыре «Продолжить…» с разным откатом. Прежде было
        // две строки (режим и отдельно откат), и человек читал про откат, даже
        // когда стояло «Остановиться».
        afterCallRow = addValueButton { pickAfterCallMode() }
        // 30.09.2026: строку «Продолжать чтение после прерывания другим плеером»
        // убрали (Серж: «сделать чтобы было включено и всё»): возврат звука после
        // чужого плеера работает всегда, настройки у него больше нет.
        // 30.09.2026: три галочки «останавливать чтение» — вместо одной строки с
        // окном. В названии каждой сказано, что она делает, и окно с длинным
        // сообщением не нужно. Сторожа экрана и переворота читают настройку на
        // месте, поэтому включённое начинает работать сразу, без перезапуска
        // чтения (наушники движок перечитывает при следующем старте чтения).
        addCheck(
            R.string.headphones_pause_title, MainActivity.KEY_PAUSE_HEADSET, true,
        )
        addCheck(
            R.string.pause_on_screen_title, MainActivity.KEY_PAUSE_ON_SCREEN, false,
        ) {
            ScreenOnPause.sync()
        }
        addCheck(
            R.string.pause_face_down_title, MainActivity.KEY_PAUSE_FACE_DOWN, false,
            hintRes = R.string.pause_face_down_hint,
        ) {
            FaceDownPause.sync()
        }

        // 24.10.2026: две галочки про прокрутку («Прокручивать экран за чтением» и
        // «Читать с того места, куда прокрутил») убраны — Серж: «очень много
        // настроек получается». Вместо них была ОДНА строка о том, где держать
        // читаемое предложение; 30.10.2026 убрали и её (тестер: «чтобы меньше было
        // путаницы») — теперь при переходах фраза встаёт наверх, а по ходу чтения
        // страница переворачивается сама (см. MainActivity.showCurrent).
        // Сама прокрутка (KEY_SCROLL, KEY_SCROLL_PLACE, KEY_SCROLL_FOLLOW) осталась
        // в коде включённой и больше настройкой не рулится (см. MainActivity).
    }

    // ---------------- «Чтение»: строки-выборы (30.09.2026) ----------------

    /** Пять переходов, у каждого до 30.09.2026 была своя галочка «читать сразу».
     *  Порядок тот же, что был у галочек в разделе. С 20.12.2026 все пять пишет
     *  одна галочка [R.string.jump_play_check] (см. [addCheckMulti]); чтение
     *  по-прежнему спрашивает каждый ключ на месте, поэтому прежний набор человека
     *  не пропадает, а второй двери на тот же вопрос в настройках нет.
     *  Прежние jumpPlayPreset, jumpPlayLabel, refreshJumpPlayDetails и окно
     *  pickJumpPlay удалены вместе со строкой-выбором. */
    private val jumpPlayKeys = listOf(
        MainActivity.KEY_TAP_TO_PLAY,
        MainActivity.KEY_TOC_PLAY,
        MainActivity.KEY_BM_PLAY,
        MainActivity.KEY_SEARCH_PLAY,
        MainActivity.KEY_NAV_PLAY,
    )

    // 30.09.2026: окна «что останавливает чтение» и «что прокрутка делает с
    // местом и голосом» убраны — вместо них галочки прямо в разделе (см.
    // buildReadingGroup). Вместе с окнами ушли pauseStopKeys, pauseStopLabel,
    // refreshPauseStopRow, pickPauseStop, scrollWhatLabel и pickScrollWhat.

    /** Ползунок скорости/тона по списку значений [values] (RateSteps): свайп
     *  TalkBack двигает ровно на одну десятую (0.6 → 0.7 → 0.8), а не на сотые
     *  (1.06). У скорости список длиннее — 0.5–10.0 (msg3933, с 05.10.2026), у
     *  тона прежний, до
     *  2.0. Подпись-значение обновляется над ползунком, [apply] применяет
     *  значение к плееру сразу. */
    private fun addRateSlider(
        key: String,
        labelRes: Int,
        cd: String,
        values: List<Float>,
        stepOf: ((Float) -> Int)? = null,
        apply: (Float) -> Unit,
    ) {
        val ticks = values.lastIndex
        fun valueOf(p: Int): Float = values[p.coerceIn(0, ticks)]
        fun progressOf(v: Float): Int = RateSteps.indexOf(values, v)

        val cur = prefs.getFloat(key, 1f)
        val startP = progressOf(cur)
        val startV = valueOf(startP)
        val label = TextView(act).apply {
            text = getString(labelRes, rateLabel(startV))
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(0, 0, 0, dp(2))
            // 29.10.2026, просьба Сержа: ползунок — ОДНА остановка диктора.
            // Подпись видна глазам, но в обход скринридера не попадает; её текст
            // назван в contentDescription ползунка, значение — в stateDescription.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content().addView(label)

        val seek = RateSeekBar(act).apply {
            max = ticks
            progress = startP
            contentDescription = cd
            // 06.10.2026: свайп скринридером — свой шаг на каждом участке шкалы
            // (у скорости 0.1 внизу, 0.2 в середине, 0.5 наверху) вместо пятой
            // части диапазона, как даёт платформа. Без [stepOf] (тон) — одна
            // ступень списка, то есть 0.1.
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
                prefs.edit { putFloat(key, v) }
                apply(v)
                announce(v)
                label.text = getString(labelRes, rateLabel(v))
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        content().addView(seek, lp().apply { bottomMargin = dp(6) })
    }

    /** Ползунок громкости чтения (0..100%). Значение хранится как Float 0..1
     *  в том же KEY_VOLUME, что громкость в старом окне «Голос и речь»
     *  (переехала сюда в #1102) — единый источник для чтения. */
    private fun addVolumeSlider(
        key: String = MainActivity.KEY_VOLUME,
        labelRes: Int = R.string.volume_value,
        apply: (Float) -> Unit = { MainActivity.active?.player?.volume = it },
    ) {
        val startP = Math.round(prefs.getFloat(key, 1f) * 100).coerceIn(0, 200)
        val label = TextView(act).apply {
            text = getString(labelRes, startP)
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(0, 0, 0, dp(2))
            // Ползунок — одна остановка диктора (см. addRateSlider).
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content().addView(label)

        val cd = getString(R.string.volume_cd)
        val seek = RateSeekBar(act).apply {
            max = 200
            progress = startP
            contentDescription = cd
            a11yStep = 5 // проценты: свайп — 5%, а не 10% (см. [RateSeekBar])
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
                prefs.edit { putFloat(key, v) }
                apply(v)
                announce(progress)
                label.text = getString(labelRes, progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        content().addView(seek, lp().apply { bottomMargin = dp(6) })
    }

    /** Раздел «Внешний вид» (30.10.2026) — всё про то, КАК выглядит книга: размер
     *  текста, контрастность, подсветка читаемой фразы и цвет нижних кнопок.
     *
     *  Строки идут от самого нужного слабовидящему: сначала размер, потом
     *  контраст, потом подсветка и кнопки. Ничего про то, ЧТО показывать в книге —
     *  это осталось в «Экране книги» (решение Сержа: «чтобы люди понимали сразу,
     *  где это»). */
    private fun buildAppearanceGroup() {
        // Ползунок «Размер шрифта книги»: 12…50 sp шагом 2, 20 — прежний обычный.
        addFontSlider()

        // 30.10.2026 (решение Сержа): галочки «Высокая контрастность» БОЛЬШЕ НЕТ.
        // «На тёмной теме она ничего не меняет, инвертирует сам телефон — убрать,
        // нахрен не нужно». Инверсию и контраст даёт сам Android (тёмная тема,
        // инверсия цветов), а наша галочка только путала. Тема
        // `Theme.BookVoice.Contrast` осталась в ресурсах и в `Palette`, но окна её
        // больше не выбирают: `Palette.KEY` никто не включает. НЕ возвращать без
        // просьбы Сержа.

        // 30.10.2026: цвет подсветки читаемой фразы. На чёрной теме подсветка из
        // темы почти не видна — «серенькая», и «обратные цвета» решают это лучше
        // всего (не надо различать оттенки).
        selColorRow = addValueButton { pickSelColor() }

        // 30.10.2026: цвет кнопок окна книги. Ночью светлые кнопки бьют по
        // глазам — синие или почти чёрные много тише.
        btnColorRow = addValueButton { pickBtnColor() }
    }

    /** Выбор цвета подсветки читаемой фразы (30.10.2026). Пункты называются тем,
     *  что человек увидит («белый фон, чёрные буквы»), а не терминами палитры.
     *  После выбора открытая книга перекрашивается сразу ([MainActivity.repaintHighlight]),
     *  иначе выбор выглядел бы непринятым до возвращения в книгу. */
    private fun pickSelColor() {
        val cur = SelColor.value(act)
        val labels = SelColor.VALUES.map { getString(SelColor.labelRes(it)) }.toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sel_color_title)
            .setSingleChoiceItems(labels, SelColor.VALUES.indexOf(cur)) { d, which ->
                SelColor.set(act, SelColor.VALUES[which])
                d.dismiss()
                Diag.log(act, "ui", "подсветка читаемой фразы: ${SelColor.VALUES[which]}")
                MainActivity.active?.repaintHighlight()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Выбор цвета нижнего ряда кнопок (30.10.2026, «ночью кнопки бьют по глазам»). */
    private fun pickBtnColor() {
        val cur = BtnColor.value(act)
        val labels = BtnColor.VALUES.map { getString(BtnColor.labelRes(it)) }.toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.btn_color_title)
            .setSingleChoiceItems(labels, BtnColor.VALUES.indexOf(cur)) { d, which ->
                BtnColor.set(act, BtnColor.VALUES[which])
                d.dismiss()
                Diag.log(act, "ui", "цвет нижних кнопок: ${BtnColor.VALUES[which]}")
                MainActivity.active?.applyButtonColors()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun buildReaderGroup() {
        // 30.09.2026: подсказки здесь больше нет — галочки живут в подразделе
        // «Что показывать в книге», и там же сказано, что значит галочка. Здесь
        // строка говорит состояние числом, и этого довольно.
        // Конструктор экрана чтения (#58): какие элементы читалки показывать.
        // Применяется в MainActivity.onStart (applyReaderUi) при возврате в книгу.
        showGroupRow = addValueButton { openShowSub() }

        // 30.09.2026: строк «простой экран» («Оставить только самое нужное» и
        // «Вернуть все кнопки») здесь больше нет — Серж попросил их убрать.
        // Набор галочек человек собирает сам в подразделе «Что показывать в книге».

        // 15.10.2026: «Разбор книги» — каким способом книга делится на части
        // (как в файле или нашими правилами). Место ей в «Чтении»: это про то,
        // каким придёт текст в книгу, а не про вид экрана. Выбор — диалогом, как
        // у «После звонка»: два способа надо слышать словами, а подсказка строки
        // называет выбранный — по ней слышно, что выбор сработал.
        parseModeRow = addMenuRow(
            getString(R.string.settings_parse_title),
            getString(R.string.settings_parse_hint, parseModeLabel(ParsePrefs.mode(act))),
        ) { pickParseMode() }

        // msg5923/5931: системные кнопки («назад/домой/недавние») — тоже про то,
        // что видно на экране книги. Строка последняя в разделе.
        // 20.12.2026 (просьба Сержа): раньше это была кнопка-цикл из трёх значений —
        // нажал не туда, и чтобы вернуться, надо крутить дальше, а диктор говорил
        // инфинитив («показывать»). Теперь это подраздел: заходишь и выбираешь
        // способ, текущий помечен.
        readerBarsRow = addMenuRow(
            getString(R.string.reader_bars_title),
            getString(R.string.reader_bars_now, readerBarsLabel()),
        ) { openBarsSub() }
    }

    /** Подраздел «Системные кнопки» (20.12.2026, просьба Сержа): три способа,
     *  выбор одним касанием, текущий помечен радиодоткой — диктор говорит
     *  «выбрано». Значение применяется сразу, как это делал прежний цикл. */
    private fun openBarsSub() {
        subsection = Subsection.BARS
        screenTitle(getString(R.string.reader_bars_title))
        content().removeAllViews()
        addHint(getString(R.string.reader_bars_intro))
        barRows.clear()
        for (value in readerBarsValues) {
            barRows.add(
                RadioButton(act).apply {
                    text = readerBarsOptionLabel(value)
                    textSize = 17f
                    isChecked = readerBarsMode() == value
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                    setOnClickListener { setBarsMode(value) }
                }.also { content().addView(it, lp()) }
            )
        }
        scrollTop()
        binding.tvTitle.showStatus(getString(R.string.reader_bars_title))
    }

    /** Выбранный способ: запомнить, применить, пометить остальные строки и сказать словами. */
    private fun setBarsMode(value: Int) {
        prefs.edit { putInt(MainActivity.KEY_READER_BARS, value) }
        ReaderBars.sync()
        Diag.log(act, "ui", "системные кнопки: ${readerBarsOptionLabel(value)}")
        barRows.forEachIndexed { index, rb -> rb.isChecked = readerBarsValues[index] == value }
        readerBarsRow?.text = valueLine(
            getString(R.string.reader_bars_title),
            getString(R.string.reader_bars_now, readerBarsLabel()),
        )
        val hint = readerBarsHint()
        binding.tvTitle.showStatus(
            listOfNotNull(
                getString(R.string.reader_bars_now, readerBarsLabel()),
                hint,
            ).joinToString(". ")
        )
    }

    /** Название способа словами, с заглавной — как он стоит в списке. */
    private fun readerBarsOptionLabel(value: Int): String = getString(
        when (value) {
            MainActivity.BARS_HIDE_READING -> R.string.reader_bars_reading
            MainActivity.BARS_HIDE_BOOK -> R.string.reader_bars_book
            else -> R.string.reader_bars_show
        }
    )

    // 30.09.2026: строки «простой экран» (msg5730) убраны (Серж: «в меню книги
    // убери две настройки — показывать только нужное и показывать все кнопки»).
    // Работали они так: разом проставляли галочки из подраздела «Что показывать
    // в книге» — либо самое нужное (кнопка чтения, ползунок, место и «⋮»), либо
    // всё подряд. Теперь набор человек собирает сам теми же галочками; строки
    // `reader_simple_*` и `reader_all_*` удалены вместе с кодом, как и константа
    // SIMPLE_KEEP со списком «что оставить».

    /** Ползунок «Размер шрифта книги» (30.10.2026, просьба тестера).
     *
     *  Пришёл на место строки «Размер текста» с тремя положениями: просили мельче
     *  обычного (на экран влезало два абзаца), поэтому ручка стала ЧИСЛОМ — от 12
     *  до 50 sp шагом 2, где 20 — прежний обычный. Хранит и отдаёт его [BookFont],
     *  потому что то же число меняет щипок на странице книги: ручки две, значение
     *  одно.
     *
     *  Меняет сразу и без пересоздания окна — при желании видно на открытой книге
     *  ([MainActivity.applyBookFontSize]). Значение озвучивает сам ползунок
     *  (`stateDescription`), как ползунки скорости и громкости. */
    private fun addFontSlider() {
        val label = TextView(act).apply {
            text = getString(R.string.book_font_value, BookFont.sp(act))
            textSize = 17f
            setTextColor(Palette.INK)
            setPadding(0, 0, 0, dp(2))
            // Ползунок — одна остановка диктора (см. addRateSlider).
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        content().addView(label)

        val cd = getString(R.string.book_font_title)
        val seek = RateSeekBar(act).apply {
            max = BookFont.LAST_TICK
            progress = BookFont.tick(act)
            contentDescription = cd
            // Один шаг на свайп — это и есть шаг шкалы (2 sp).
            a11yStep = 1
        }
        fun announce(tick: Int) {
            val txt = BookFont.spOf(tick).toString()
            if (Build.VERSION.SDK_INT >= 30) seek.stateDescription = txt
            else seek.contentDescription = "$cd, $txt"
        }
        announce(BookFont.tick(act))
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val sp = BookFont.spOf(progress)
                BookFont.set(act, sp)
                announce(progress)
                label.text = getString(R.string.book_font_value, sp)
                // Открытая книга — сразу нового размера: иначе настройка выглядела
                // бы сломанной, пока человек в неё не вернётся.
                MainActivity.active?.applyBookFontSize()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        content().addView(seek, lp().apply { bottomMargin = dp(6) })
    }

    /** Название режима разбора словами ([ParsePrefs.mode]): «Как в файле» или
     *  «Правила». И подсказка строки, и пункты диалога берут слова отсюда —
     *  человек слышит один и тот же режим одними и теми же словами. */
    private fun parseModeLabel(mode: String): String = getString(
        if (mode == ParsePrefs.MODE_FILE) R.string.settings_parse_file
        else R.string.settings_parse_rules
    )

    /** Выбор «Разбор книги»: как в файле или нашими правилами. Два пункта — как
     *  у «После звонка» ([pickAfterCallMode]). После выбора переписываем ТОЛЬКО
     *  текст строки ([refreshRows]), раздел не пересобираем: пересборка уводила
     *  фокус диктора (жалоба Сержа 06.10.2026). Иначе подсказка строки осталась бы
     *  прежней и выглядело бы, будто настройка не работает. */
    private fun pickParseMode() {
        val modes = arrayOf(ParsePrefs.MODE_FILE, ParsePrefs.MODE_RULES)
        val labels = modes.map { parseModeLabel(it) }.toTypedArray()
        // 20.12.2026 (просьба Сержа): раньше это был просто список из двух строк, и
        // ни одна не была помечена — диктор не мог сказать, какой способ стоит
        // сейчас. Теперь те же два способа лежат списком ОДНОГО выбора
        // (setSingleChoiceItems): у выбранного стоит пометка, а внизу — «Закрыть».
        val cur = modes.indexOf(ParsePrefs.mode(act)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.settings_parse_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                val mode = modes[which]
                ParsePrefs.setMode(act, mode)
                Diag.log(act, "ui", "разбор книги: ${parseModeLabel(mode)}")
                d.dismiss()
                refreshRows()
                binding.tvTitle.showStatus(
                    getString(R.string.settings_parse_changed, parseModeLabel(mode))
                )
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    internal fun saveNavigation(state: Bundle) {
        state.putString("settings_group", group?.name)
        state.putString("settings_subsection", subsection?.name)
        state.putInt("settings_scroll", binding.scroll.scrollY)
    }

    internal fun restoreNavigation(state: Bundle) {
        val name = state.getString("settings_group")
        val g = Group.entries.firstOrNull { it.name == name }
        if (g == Group.EXPERIMENTAL && !ExpertPrefs.isOn(act)) return
        if (g != null) openGroup(g, announce = false)
        val sub = state.getString("settings_subsection")
        val savedSubsection = Subsection.entries.firstOrNull { it.name == sub && it.parent == g }
        when (savedSubsection) {

            Subsection.BACKUP -> openBackupSub()
            Subsection.SYNC -> openSyncSub()
            Subsection.SHOW -> openShowSub()
            Subsection.BARS -> openBarsSub()
            null -> Unit
        }
        binding.scroll.doOnLayout {
            if (group == g && subsection == savedSubsection) {
                binding.scroll.scrollTo(0, state.getInt("settings_scroll"))
            }
        }
    }

    /** Диалог выбора числа для прыжка (msg5234): готовый ряд чисел, а не ввод с
     *  клавиатуры — незрячему выбор из списка дешевле, а нужны круглые значения.
     *  [forward] — какое из двух чисел правим; в названиях пунктов слово
     *  «предложение» стоит в правильной форме (sentencesPhrase). */
    private fun pickJumpSteps(key: String, forward: Boolean) {
        val cur = prefs.getInt(key, MainActivity.JUMP_DEFAULT)
        val checked = MainActivity.JUMP_STEPS.indexOf(cur).coerceAtLeast(0)
        val labels = MainActivity.JUMP_STEPS
            .map { MainActivity.sentencesPhrase(act, it) }
            .toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle(if (forward) R.string.jump_fwd_dialog else R.string.jump_back_dialog)
            .setSingleChoiceItems(labels, checked) { d, which ->
                prefs.edit { putInt(key, MainActivity.JUMP_STEPS[which]) }
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Строка прыжка: «Прыжок вперёд: 15 предложений» (msg5234). */
    private fun jumpRowText(titleRes: Int, key: String): CharSequence =
        valueLine(
            getString(titleRes),
            MainActivity.sentencesPhrase(act, prefs.getInt(key, MainActivity.JUMP_DEFAULT))
        )

    /** Строки свайпов вправо/влево (#77). Раньше были отдельным разделом «Жесты»,
     *  по просьбе перенесены в «Управление». Палитра действий общая с ридером
     *  (MainActivity.GESTURE_ACTIONS): выбранный id хранится в prefs и читается
     *  диспетчером жестов при свайпе. msg2455: серая подсказка над строками убрана —
     *  в разделе остаются только сами строки выбора. */
    private fun addGestureRows() {
        gestureRightRow = addValueButton {
            // msg5220: по умолчанию «по всем заголовкам» — как свайп ходил раньше.
            pickGesture(MainActivity.KEY_GESTURE_RIGHT, MainActivity.G_NEXT_HEADER, R.string.gesture_choose_right)
        }
        gestureLeftRow = addValueButton {
            pickGesture(MainActivity.KEY_GESTURE_LEFT, MainActivity.G_PREV_HEADER, R.string.gesture_choose_left)
        }
    }

    /** Четыре кнопки читалки по три строки (msg5266/msg5707): видна ли кнопка,
     *  что делает по короткому нажатию, что по долгому. Подписи постоянные и
     *  называют место кнопки на экране («нижняя левая: долгое нажатие»); значение
     *  — выбранное действие. Идём по порядку [MainActivity.READER_BUTTONS]
     *  (верхние главы, нижние предложения), поэтому тройки идут подряд и
     *  читаются как список кнопок. */
    private fun addReaderButtonRows() {
        // Раздел перестраивается на каждый вход (и на возврате из подраздела) —
        // список строк надо очистить, иначе старые кнопки остаются в нём навсегда
        // и refreshRows() пишет текст в мёртвые вьюхи.
        buttonActionRows.clear()
        for (b in MainActivity.READER_BUTTONS) {
            val pos = getString(b.posRes)
            // 0.4.86 (msg7026): галочки «видна» здесь больше нет — все «что видно»
            // собраны в одном подразделе «Что показывать в книге» («Экран книги»).
            // Связь с кнопкой не потерялась: строка действия сама говорит, что
            // кнопка спрятана (см. [actionRowText]), и только у спрятанных.
            buttonActionRows.add(
                addActionRow(
                    b.key, b.def,
                    getString(R.string.btn_action_short_title, pos),
                    b.uiKey,
                )
            )
            buttonActionRows.add(
                addActionRow(
                    b.longKey, b.longDef,
                    getString(R.string.btn_action_long_title, pos),
                    b.uiKey,
                )
            )
        }
    }

    /** Строка-значение одного действия кнопки читалки: тап открывает общую
     *  палитру действий (pickAction), текст обновляется в [refreshRows].
     *  [uiKey] — ключ «показывать кнопку»: по нему строка сообщает, что кнопка
     *  спрятана. */
    private fun addActionRow(
        key: String,
        def: String,
        title: String,
        uiKey: String,
    ): ButtonActionRow {
        val btn = addValueButton { pickAction(key, def, title) }
        return ButtonActionRow(key, def, title, btn, uiKey)
    }

    /** Текст строки действия: «нижняя левая: долгое нажатие: Ничего не делать».
     *  Кнопка спрятана — говорим и это (0.4.86, msg7026): галочка «видна» теперь
     *  в другом подразделе, и без пометки связь потерялась бы. Пометка есть
     *  только у спрятанных строк. */
    private fun actionRowText(r: ButtonActionRow): CharSequence {
        val hidden = !prefs.getBoolean(r.uiKey, true)
        val who = if (hidden) getString(R.string.btn_action_hidden, r.title) else r.title
        return valueLine(who, gestureLabel(prefs.getString(r.key, r.def) ?: r.def))
    }

    /** Строки кнопок гарнитуры „назад/вперёд“ (msg2136). msg2527: жили в отдельном
     *  подразделе (openHeadsetSub); msg5685/5699 подраздел убран — строки стоят
     *  прямо в «Кнопках и жестах» (openControlsSub), в общей группе кнопок.
     *  У каждой кнопки свой выбор шага: „Выключено“ /
     *  предложение / абзац / глава. msg2455: серая подсказка над строками убрана —
     *  на экране остаются только сами строки выбора. */
    private fun addHeadsetRows() {
        headsetPrevRow = addValueButton {
            pickHeadset(MainActivity.KEY_HS_PREV)
        }
        headsetNextRow = addValueButton {
            pickHeadset(MainActivity.KEY_HS_NEXT)
        }
        // msg5295: отдельной строки «Шаг „главы“ на гарнитуре» больше нет — уровень
        // живёт в самом шаге (три пункта «Глава» в списке кнопки), как у свайпов и
        // кнопок читалки. Строка msg5230 убрана, ключ CH_NAV остался только
        // источником разового переноса (MainActivity.migrateHeadsetStep).
    }

    /** Диалог выбора шага для одной кнопки гарнитуры. */
    private fun pickHeadset(key: String) {
        val values = arrayOf(
            MainActivity.HS_OFF, MainActivity.HS_SENTENCE,
            MainActivity.HS_PARAGRAPH, MainActivity.HS_CHAPTER,
            MainActivity.HS_MAJOR, MainActivity.HS_HEADER,
            MainActivity.HS_SENT_N,
        )
        val cur = values.indexOf(
            prefs.getString(key, MainActivity.HS_SENTENCE) ?: MainActivity.HS_SENTENCE
        ).coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.gesture_choose_title)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.headset_off),
                    getString(R.string.headset_sentence),
                    getString(R.string.headset_paragraph),
                    getString(R.string.headset_chapter),
                    // msg5295: три уровня «главы» отдельными пунктами — ровно те,
                    // что уже есть у свайпов и кнопок читалки.
                    getString(R.string.headset_major),
                    getString(R.string.headset_header),
                    // msg5250: прыжок — направление даёт сама кнопка, поэтому в
                    // пункте стоит число ИМЕННО этой кнопки («вперёд» или «назад»).
                    MainActivity.sentencesPhrase(act, headsetJumpCount(key)).let {
                        getString(R.string.headset_sent_n, it)
                    },
                ),
                cur,
            ) { d, which ->
                prefs.edit { putString(key, values[which]) }
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Сколько предложений мотает кнопка гарнитуры [key] (msg5250): у «вперёд» —
     *  число из настройки «прыжок вперёд», у «назад» — из «прыжок назад», как и
     *  на экране чтения. */
    private fun headsetJumpCount(key: String): Int =
        MainActivity.jumpCount(prefs, forward = key == MainActivity.KEY_HS_NEXT)

    /** Название выбранного шага кнопки гарнитуры — для строки-резюме. */
    private fun headsetLabel(id: String?, key: String): String = when (id) {
        MainActivity.HS_SENTENCE -> getString(R.string.headset_sentence)
        MainActivity.HS_PARAGRAPH -> getString(R.string.headset_paragraph)
        MainActivity.HS_CHAPTER -> getString(R.string.headset_chapter)
        MainActivity.HS_MAJOR -> getString(R.string.headset_major)
        MainActivity.HS_HEADER -> getString(R.string.headset_header)
        // msg5250: у прыжка в строке видно, на сколько она мотает именно здесь.
        MainActivity.HS_SENT_N -> getString(
            R.string.headset_sent_n,
            MainActivity.sentencesPhrase(act, headsetJumpCount(key)),
        )
        else -> getString(R.string.headset_off)
    }

    /** Диалог выбора действия для одного свайпа (общая палитра жестов). Заголовок
     *  называет направление свайпа (msg2547): «Действие свайпа вправо»/«…влево». */
    private fun pickGesture(key: String, def: String, titleRes: Int) {
        pickAction(key, def, getString(titleRes))
    }

    /** Тот же список действий, но заголовок — готовая строка (msg5266): кнопкам
     *  читалки он собирается из места кнопки и вида нажатия, а не лежит
     *  отдельным ресурсом на каждую из восьми строк. */
    private fun pickAction(key: String, def: String, title: CharSequence) {
        // msg5234: название действия собирается общим помощником — у прыжка в нём
        // стоит число из настроек, поэтому список показываем в момент открытия.
        val labels = MainActivity.GESTURE_ACTIONS
            .map { MainActivity.gestureActionLabel(act, prefs, it.first) }
            .toTypedArray()
        val cur = prefs.getString(key, def) ?: def
        val idx = MainActivity.GESTURE_ACTIONS.indexOfFirst { it.first == cur }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(title)
            .setSingleChoiceItems(labels, idx) { d, which ->
                prefs.edit { putString(key, MainActivity.GESTURE_ACTIONS[which].first) }
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Имя действия по его id из палитры жестов (для строк-резюме и подписи раздела). */
    private fun gestureLabel(id: String?): String =
        MainActivity.gestureActionLabel(act, prefs, id ?: "")


    /** Раздел «Кнопки и жесты» (20.12.2026, просьба Сержа). Раньше это были ДВЕ
     *  двери на одно: раздел «Управление» со строкой «Кнопки и жесты» внутри, а
     *  подсказки у них пересказывали друг друга. Теперь один раздел, в нём всё,
     *  чем человек управляет чтением, кроме самого экрана: вибрация, свайпы,
     *  короткое и долгое нажатие каждой кнопки, гарнитура, прыжок и выход
     *  кнопкой «назад». Подраздел openControlsSub удалён вместе со строкой-
     *  переходом; «Стартовый экран» с 25.12.2026 живёт в «Чтении» — он не про
     *  кнопки. */
    private fun buildStartGroup() {
        // msg1254: тактильное подтверждение действий (книга удалена/скачана, копия,
        // закладка/цитата и т.д.). Один общий рубильник — снял галочку, вибраций нет.
        addCheck(R.string.vibrate_title, Vibra.KEY_VIBRATE, true)
        addHeading(getString(R.string.controls_section_swipes))
        addGestureRows()
        // msg2695/2699: долгое нажатие кнопки «▶» стоит рядом с остальными
        // назначаемыми кнопками, а не отдельной строкой в другом разделе.
        val playLongOptions = listOf(
            getString(R.string.play_long_sleep) to MainActivity.PLAY_LONG_SLEEP,
            getString(R.string.play_long_off) to MainActivity.PLAY_LONG_OFF,
        )
        addHeading(getString(R.string.controls_section_buttons))
        playLongRow = addValueButton {
            val cur = prefs.getString(MainActivity.KEY_PLAY_LONG, MainActivity.PLAY_LONG_SLEEP)
                ?: MainActivity.PLAY_LONG_SLEEP
            val checked = playLongOptions.indexOfFirst { it.second == cur }.coerceAtLeast(0)
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.play_long_dialog)
                .setSingleChoiceItems(playLongOptions.map { it.first }.toTypedArray(), checked) { d, which ->
                    prefs.edit { putString(MainActivity.KEY_PLAY_LONG, playLongOptions[which].second) }
                    d.dismiss()
                    refreshRows()
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
        }
        // msg5266: у каждой из четырёх кнопок читалки два действия — короткое и
        // долгое нажатие; оба выбираются здесь из той же палитры, что у свайпов.
        addReaderButtonRows()
        // msg2527: кнопки гарнитуры жили отдельным подразделом — теперь стоят
        // строками здесь, третьего уровня в настройках не осталось.
        addHeading(getString(R.string.controls_section_headset))
        addHeadsetRows()
        // msg5234: прыжок — шаг сразу на несколько предложений, число выбирается
        // здесь (своё для «вперёд» и «назад»), а сам прыжок появляется пунктом в
        // общем списке действий — на кнопке читалки, на свайпе и на кнопке
        // гарнитуры. Подсказки под заголовком больше нет.
        addHeading(getString(R.string.controls_section_jump))
        jumpFwdRow = addValueButton { pickJumpSteps(MainActivity.KEY_JUMP_FWD, forward = true) }
        jumpBackRow = addValueButton { pickJumpSteps(MainActivity.KEY_JUMP_BACK, forward = false) }
        // #43: куда уходить кнопкой «назад» из открытой книги. Стоит последней:
        // это про выход, а не про переходы по тексту.
        exitRow = addValueButton {
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.exit_dialog)
                .setSingleChoiceItems(
                    arrayOf(
                        getString(R.string.exit_library),
                        getString(R.string.exit_desktop),
                    ),
                    if (prefs.getString(MainActivity.KEY_EXIT, MainActivity.EXIT_LIBRARY) == MainActivity.EXIT_LIBRARY) 0 else 1,
                ) { d, which ->
                    prefs.edit {
                        putString(
                            MainActivity.KEY_EXIT,
                            if (which == 0) MainActivity.EXIT_LIBRARY else MainActivity.EXIT_DESKTOP,
                        )
                    }
                    d.dismiss()
                    refreshRows()
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
        }
    }

    /** Строка «Стартовый экран». До 20.12.2026 жила в «Кнопках и жестах»,
     *  потом на неделю уехала в «Разное»; 25.12.2026 по просьбе Сержа встала
     *  первой строкой в «Чтении» — это про начало: что приложение показывает на
     *  старте и читается ли книга сразу. */
    private fun buildStartScreenRow() {
        startRow = addValueButton {
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.start_screen_dialog)
                .setSingleChoiceItems(
                    arrayOf(
                        getString(R.string.start_screen_library),
                        getString(R.string.start_screen_last),
                    ),
                    startIndex(),
                ) { d, which ->
                    prefs.edit {
                        putString(
                            MainActivity.KEY_START,
                            if (which == 0) MainActivity.START_LIBRARY else MainActivity.START_LAST,
                        )
                    }
                    d.dismiss()
                    refreshRows()
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
        }
    }

    private fun buildLibraryGroup() {
        // 30.09.2026: без «Доступа ко всем файлам» часть книг на полке просто не
        // открывается (Android прячет чужие файлы), и человек об этом не знает —
        // доступ просили только при записи. Показываем это первой строкой раздела,
        // пока доступа нет: касание открывает системный экран.
        // 24.10.2026, просьба Сержа: касание открывает системный экран СРАЗУ, без
        // нашего окна с объяснением — на экране один переключатель, объяснение там
        // же. Лишний шаг в настройках только путал (человек ждал, что приложение
        // зайдёт само).
        allFilesRow = addMenuRow(
            getString(R.string.all_files_missing_row),
            getString(R.string.all_files_missing_hint),
        ) { AllFiles.openSettings(act) }
        // 07.10.2026, просьба Сержа: книга дочитана — читалка предлагает удалить
        // её (см. ReaderEngine.armEndAsk). Галочка выключает этот вопрос; читается
        // она на каждом конце книги, поэтому применяется сразу. Стоит первой
        // строкой раздела — новое ищут сверху.
        addCheck(
            R.string.ask_delete_end_title,
            ReaderEngine.KEY_ASK_DELETE_END,
            ReaderEngine.ASK_DELETE_END_DEFAULT,
        )
        // 16.12.2026 (просьба Сержа): в конце книги серии предлагать следующую.
        // Рядом с вопросом про удаление дочитанной — это тот же момент и то же
        // окно, держать их врозь значит заставлять человека искать.
        addCheck(
            R.string.next_series_title,
            MainActivity.KEY_NEXT_SERIES,
            true,
            R.string.next_series_hint,
        )
        // Обложки карточек-сетки (23.09.2026): владелец просил и обложки, и
        // галочку, чтобы их выключать. Стоит первой в разделе — новое ищут
        // сверху. Работает только в виде «Сетка»; список остаётся строками,
        // а озвучка карточек от галочки не зависит вовсе. Применяется сразу
        // при возврате на полку: она перечитывает галочку в resume().
        addCheck(
            R.string.lib_covers_title,
            LibraryActivity.KEY_LIB_COVERS,
            LibraryActivity.LIB_COVERS_DEFAULT,
        )
        // 29.10.2026, просьба Сержа: листание вкладок полки свайпом влево-вправо
        // можно выключить. Галочка читается в момент жеста, поэтому применяется
        // сразу — полка живёт под настройками.
        addCheck(
            R.string.lib_swipe_title,
            LibraryActivity.KEY_LIB_SWIPE,
            LibraryActivity.LIB_SWIPE_DEFAULT,
        )
        // 16.12.2026, просьба Сержа: «если книг автора в серии больше одной —
        // сворачиваемый список, чтобы они не сваливались в один». Группы работают
        // на любой вкладке и в обоих видах; снятая галочка возвращает плоский список
        // книг — откат в одно касание, потому что группировка меняет порядок показа.
        addCheck(
            R.string.lib_series_groups_title,
            LibraryActivity.KEY_LIB_SERIES_GROUPS,
            true,
            R.string.lib_series_groups_hint,
        )
        // 30.09.2026: подсказки у этой галочки больше нет — из названия всё
        // понятно (Серж: «некоторые пункты вообще очевидные»).
        // Вкладки Библиотеки (#97, переехали из «Интерфейса» msg5317): порядок и
        // видимость верхних фильтров «Читаю/Новые/Прочитанные/Все» — это про
        // полку, а не про экран книги, поэтому и живут в «Библиотеке». «Все»
        // скрыть нельзя; активную и последнюю видимую тоже.
        addHint(getString(R.string.lib_tabs_hint))
        tabRowButtons.clear()
        for (mode in LibraryActivity.tabsOrder(prefs)) {
            val row = addValueButton { tabActions(mode) }
            row.tag = mode
            tabRowButtons.add(mode to row)
        }
        resetTabsRow = addButton(getString(R.string.lib_tabs_reset)) { resetTabs() }

        folderRow = addValueButton {
            // 30.09.2026, просьба Сержа: без промежуточного окошка. Касание строки
            // сразу открывает системный выбор папки — и когда папки ещё нет, и когда
            // её меняют. Окошко с одной строкой «Сменить папку» и кнопкой «Закрыть»
            // вслепую только путало: строка списка читается как текст, а не как
            // кнопка, и казалось, что менять нечем.
            openFolderPicker()
        }
        // ДОПОЛНИТЕЛЬНЫЕ ПАПКИ ДЛЯ СКАНИРОВАНИЯ (20.11.2026, просьба Сержа):
        // книги лежат в двух-трёх постоянных местах — скан при каждом открытии
        // полки проходит и по ним, человек больше не добавляет их руками.
        scanFoldersRow = addValueButton { openScanFoldersDialog() }
        // 30.09.2026: подсказки «Файлы не копируются.» здесь больше нет (Серж:
        // «убери из библиотеки эту подсказку»). Что она значила: книги остаются
        // лежать в выбранной папке, приложение их не копирует к себе — полка
        // просто показывает файлы по их адресу. Человеку это знать не обязательно,
        // а остановка в списке была лишней.
        // #44 УБРАНА (20.11.2026, предложение Сержа): отдельная «папка
        // скачивания» не нужна — каталог качает в папку книг, одна папка на
        // всё, второй выбор только путал.
        // 30.09.2026: подсказки у этой строки больше нет — сказанное в ней и так
        // видно из названия и значения (Серж: «некоторые пункты вообще очевидные,
        // давай по минимуму уберём»).
        // #45: какой формат качать из каталога по умолчанию.
        dlFormatRow = addValueButton {
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.dl_format_title)
                .setSingleChoiceItems(
                    OPDS_READABLE_FORMATS.map { it.second }.toTypedArray(),
                    dlFormatIndex(),
                ) { d, which ->
                    prefs.edit {
                        putString(
                            OpdsPrefs.KEY_DL_FMT,
                            OPDS_READABLE_FORMATS[which].first,
                        )
                    }
                    d.dismiss()
                    refreshRows()
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
        }

        // msg4895: «Разобранный текст» — сколько места занял кэш разбора (BookCache)
        // и кнопка очистки. Системная «Очистить кэш» до него не дотягивается:
        // он лежит в filesDir, то есть в данных приложения, а не в кэше.
        cacheRow = addValueButton { showCacheDialog() }

        // 16.12.2026 (просьба Сержа): полка помнит убранное, чтобы докачка серии не
        // вернула прочитанное. Память должна быть видимой и очищаемой — иначе это
        // чёрный ящик, который человек не может ни проверить, ни сбросить.
        val removed = RemovedLog.count(act)
        addMenuRow(
            getString(R.string.removed_log_title),
            if (removed == 0) getString(R.string.removed_log_empty)
            else act.qtyPlural(R.plurals.removed_log_count, removed),
        ) { showRemovedLogDialog() }

        // Резервная копия и синхронизация — каждый своим подразделом (0.4.86,
        // msg7020). Раньше обе жили прямо здесь: четыре строки копий и девять
        // строк синхронизации подряд, семнадцать остановок, и слушать их каждый
        // раз, когда зашёл поправить одну галочку, было тяжело. Снаружи теперь
        // по одной строке со статичной подсказкой; состояние — внутри, там же,
        // где сами настройки.
        backupGroupRow = addMenuRow(
            getString(R.string.backup_group_title),
            getString(R.string.backup_group_hint),
        ) { openBackupSub() }
        syncGroupRow = addMenuRow(
            getString(R.string.sync_title),
            getString(R.string.sync_group_hint),
        ) { openSyncSub() }
    }

    /** Подраздел «Что показывать в книге» (0.4.86, msg7026) — все галочки
     *  видимости в одном месте: десять панелей и кнопок из списка плюс четыре
     *  кнопки-стрелки. Раньше четыре из них жили в «Кнопках и жестах» у своих
     *  кнопок: связь с действиями там была, а одного места для «что видно» не
     *  было вовсе. Теперь наоборот: видно — здесь, что делает — там, а связь
     *  держит пометка «скрыта» в строках действий (см. [actionRowText]).
     *  30.09.2026: заголовки «Панели и кнопки» и «Четыре кнопки внизу» убраны
     *  (Серж: «убрать оба заголовка, как в „Чтении“»); вдобавок второй врал — из
     *  четырёх кнопок две сверху. */
    private fun openShowSub() {
        subsection = Subsection.SHOW
        screenTitle(getString(R.string.show_group_title))
        content().removeAllViews()
        addHint(getString(R.string.reader_group_hint))
        // 20.12.2026 (просьба Сержа): строка «что писать в строке места» стояла
        // ПОСЛЕ всех галочек, хотя относилась к одной из них, — человек искал её
        // внизу и находил не сразу. Теперь она встаёт прямо под галочкой, которая
        // эту строку показывает или прячет.
        // Кнопка «Ещё» (msg3061, #101) из списка убрана: через неё открываются
        // «Действия» диктора, словарь и отправка журнала, и спрятанная она отрезала
        // дорогу к этим вещам, а найти снятую галочку слепому человеку почти
        // невозможно. Кнопка видна всегда (см. MainActivity.applyReaderUi).
        for ((res, key, def) in readerUi) {
            addCheck(res, key, def)
            if (key == MainActivity.KEY_UI_POSITION) placeLineRow = addValueButton { pickPlaceLine() }
        }
        refreshRows()
        // Четыре кнопки читалки: своё имя у каждой — «нижняя левая кнопка», а
        // видит человек состояние по самому переключателю (20.12.2026: слово
        // «видна» из имени убрано — оно спорило с выключенным состоянием).
        for (b in MainActivity.READER_BUTTONS) {
            addCheckText(
                // 20.12.2026: имя с заглавной, как у остальных галочек раздела, и без
                // слова «видна» — оно спорило с выключенным состоянием.
                getString(R.string.btn_visible_title, getString(b.posRes)).replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
                },
                b.uiKey,
                true,
            )
        }
        scrollTop()
        binding.tvTitle.showStatus(getString(R.string.show_group_title))
    }

    /** Выбор, что писать в строке места (12.11.2026, просьба Сержа). Вариантов
     *  два, и они названы тем, что человек УСЛЫШИТ на экране книги:
     *  «Глава и предложение» / «Только глава». Открытая книга обновляет строку
     *  сразу ([MainActivity.updatePosition]), иначе выбор выглядел бы непринятым
     *  до возвращения в книгу. */
    private fun pickPlaceLine() {
        val cur = PlaceLine.value(act)
        val labels = PlaceLine.VALUES.map { getString(PlaceLine.labelRes(it)) }.toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.place_line_title)
            .setSingleChoiceItems(labels, PlaceLine.VALUES.indexOf(cur)) { d, which ->
                PlaceLine.set(act, PlaceLine.VALUES[which])
                d.dismiss()
                Diag.log(act, "ui", "строка места: ${PlaceLine.VALUES[which]}")
                MainActivity.active?.updatePosition()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Сколько элементов экрана книги спрятано (0.4.86, msg7026). Число говорит
     *  строка подраздела: по ней слышно, что что-то убрано, не заходя внутрь. */
    private fun hiddenReaderUiCount(): Int {
        var n = 0
        for ((_, key, def) in readerUi) if (!prefs.getBoolean(key, def)) n++
        for (b in MainActivity.READER_BUTTONS) if (!prefs.getBoolean(b.uiKey, true)) n++
        return n
    }

    /** Подраздел «Резервные копии» (0.4.86, msg7020). Внутри — ровно то, что
     *  было в «Библиотеке», плюс [forgetSubRows] следит, чтобы ссылки на строки
     *  не пережили этот подраздел. Порядок по делу: сначала два действия (ради
     *  них сюда и заходят), потом расписание и папка. */
    private fun openBackupSub() {
        subsection = Subsection.BACKUP
        screenTitle(getString(R.string.backup_group_title))
        content().removeAllViews()
        // Чем копия отличается от синхронизации — говорим прямо: обе умеют
        // «отправить файл», и без этого человек путает два разных файла.
        addHint(getString(R.string.backup_diff_hint))
        // 30.09.2026: окна «Что включить в копию» больше нет — копия всегда
        // полная (настройки и книги). Копия для восстановления нужна целиком:
        // одни настройки без книг ничего не вернут, а окно с двумя галочками
        // стоило человеку лишнего шага при каждом создании.
        addButton(getString(R.string.backup_create)) {
            runBackupCreate(includeSettings = true, includeBooks = true)
        }
        addButton(getString(R.string.backup_restore)) {
            act.pick(SettingsPicker.BACKUP_FILE)
        }
        backupAutoRow = addValueButton { pickBackupAuto() }
        // Папка нужна только расписанию: копию можно создать кнопкой и отправить
        // в Telegram. Показываем её строкой ниже расписания и только когда оно
        // включено (см. refreshRows).
        backupDirRow = addValueButton { act.pick(SettingsPicker.BACKUP_FOLDER) }
        refreshRows()
        scrollTop()
        binding.tvTitle.showStatus(getString(R.string.backup_group_title))
    }

    /** Подраздел «Синхронизация» (0.4.86, msg7020). Порядок — по частоте: сперва
     *  включение и выбор места, потом прогон вручную, потом книги, в конце —
     *  ручной обмен файлом и след последнего прогона.
     *
     *  28.09.2026: место синхронизации выбирает владелец, а не приложение. Раньше
     *  здесь стояли две строки входа (Яндекс и Google) и отдельная строка папки, и
     *  человек читал подсказки про Яндекс, когда файл уезжал в Google. */
    private fun openSyncSub() {
        subsection = Subsection.SYNC
        screenTitle(getString(R.string.sync_title))
        content().removeAllViews()
        // 28.09.2026, просьба Сержа: подраздел сжат — длинной подсказки сверху нет,
        // строки говорят сами за себя. Выключатель стоит первым и вплотную к строке,
        // где выбрано место: «включить» и «через кого» — два первых решения, и они
        // рядом.
        // 0.4.86: галочка называлась так же, как заголовок окна, — диктор читал
        // «Синхронизация» дважды подряд. Теперь она про действие.
        addCheck(R.string.sync_enable_title, SyncStore.KEY_ON, false) { refreshRows() }
        syncPlaceRow = addValueButton { syncPlaceAction() }
        syncAccountRow = addValueButton { syncAccountAction() }
        // Строка состояния показывается ТОЛЬКО когда что-то не так (место не
        // выбрано или вход потерян): когда всё в порядке, она повторяла бы строки
        // выше — а именно этого Серж и не хотел.
        syncStateRow = addValueText().apply { visibility = android.view.View.GONE }
        addButton(getString(R.string.sync_now)) { runSyncNow() }
        booksBox = addCheck(R.string.sync_books_title, SyncStore.KEY_BOOKS, false, persist = false) { on ->
            onBooksToggle(on)
        }
        booksRow = addValueButton { pullBooksAction() }
        // Вручную файлом — одной строкой вместо двух кнопок и подсказки: выбор из
        // «отправить» и «забрать» открывается нажатием.
        addMenuRow(getString(R.string.sync_manual_row), getString(R.string.sync_manual_row_hint)) {
            syncManualAction()
        }
        syncLastRow = addValueText()
        refreshRows()
        scrollTop()
        binding.tvTitle.showStatus(getString(R.string.sync_title))
    }

    /** Обмен файлом вручную — для тех, у кого облака нет. */
    private fun syncManualAction() {
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sync_manual_row)
            .setItems(arrayOf(getString(R.string.sync_send), getString(R.string.sync_get))) { _, which ->
                if (which == 0) sendSyncFile() else act.pick(SettingsPicker.SYNC_FILE)
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Забыть строки подразделов (0.4.86, msg7020): пока «Копии» или
     *  «Синхронизация» закрыты, ссылки на их строки мертвы, а [refreshRows]
     *  зовётся и из других мест — писать в мёртвые вьюхи нельзя. */
    private fun forgetSubRows() {
        barRows.clear()
        backupDirRow = null
        backupAutoRow = null
        syncPlaceRow = null
        syncAccountRow = null
        syncStateRow = null
        syncLastRow = null
        booksRow = null
        booksBox = null
        // 0.4.86 (msg7026): галочки «что показывать» живут в подразделе — вне его
        // ссылки на них мертвы. Списка галочек для «простого экрана» больше нет:
        // сами строки «простой экран» убраны 30.09.2026.
    }

    /** Строка состояния без действия (msg6046…6078): «Последняя синхронизация: …».
     *  Кнопкой её делать нельзя — нажать нечего, а TalkBack добавил бы «кнопка». */
    private fun addValueText(): TextView {
        val tv = TextView(act).apply {
            textSize = 17f
            setTextColor(Palette.INK)
            setLineSpacing(0f, 1.1f)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        content().addView(tv)
        return tv
    }

    /** Окно памяти убранного (16.12.2026): сколько книг полка считает прочитанными и
     *  убраными, и одна кнопка, чтобы это забыть. После очистки раздел пересобирается
     *  — строка обязана показать правду сразу, а не после выхода. */
    private fun showRemovedLogDialog() {
        val n = RemovedLog.count(act)
        if (n == 0) {
            toast(getString(R.string.removed_log_empty))
            return
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(getString(R.string.removed_log_title))
            .setMessage(
                act.qtyPlural(R.plurals.removed_log_count, n) + "\n" +
                    getString(R.string.removed_log_hint)
            )
            .setPositiveButton(R.string.removed_log_clear) { _, _ ->
                RemovedLog.clear(act)
                Diag.log(act, "ui", "память убранного очищена: записей было $n")
                toast(getString(R.string.removed_log_cleared))
                openGroup(Group.LIBRARY, announce = false)
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** msg4895: сколько занял разобранный текст и его очистка. */
    private fun showCacheDialog() {
        MaterialAlertDialogBuilder(act)
            .setTitle(cacheText())
            .setMessage(getString(R.string.cache_clear_hint, BookCache.count(act)))
            .setPositiveButton(R.string.cache_clear) { _, _ ->
                BookCache.clearAll(act)
                toast(getString(R.string.cache_cleared))
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun sizeText(bytes: Long): String {
        val mb = bytes / (1024L * 1024L)
        return if (mb >= 1) getString(R.string.cache_mb, mb) else getString(R.string.cache_less_mb)
    }

    /** msg5065: «Кэш: всего 300 МБ, занято 1 МБ». Одна формулировка на строку и
     *  на заголовок окна очистки — иначе они разъедутся при первой же правке слов. */
    private fun cacheText(): String = getString(
        R.string.cache_row,
        getString(R.string.cache_title),
        sizeText(BookCache.budgetBytes()),
        sizeText(BookCache.usedBytes(act)),
    )

    /** Раздел «Разное» (20.12.2026, просьба Сержа): сюда переехали «Стартовый
     *  экран», «Не засыпать» и «Словарь произношения» — всё, что не относится ни к
     *  голосу, ни к чтению, ни к экрану, ни к кнопкам, ни к библиотеке. Сначала
     *  переключатель и три строки-настройки, потом кнопки действия. */
    private fun buildDiagGroup() {
        // 25.12.2026 (просьба Сержа): «Стартовый экран» ушёл отсюда в «Чтение» —
        // он про то, как книга начинается, а не про журнал и обновления. Здесь
        // остаются сон, словарь и обе двери к обновлениям.
        // msg4476: энергетические запреты. Тестеры на Poco и realme жаловались, что
        // с заблокированным экраном чтение замирает: система душит приложение, а
        // разрешение «не ограничивать батарею» вынимает его из Doze. Подсказкой
        // стоит тот же статус: он слышен, не заходя внутрь (msg4709).
        bgRow = addMenuRow(getString(R.string.sleep_title), bgHint()) {
            startActivity(Intent(act, SleepWindowActivity::class.java))
        }
        // 29.10.2026: «Словарь произношения» — в один шаг от неверно прочитанного
        // слова. Строка в «Голосе» осталась на месте, это вторая дверь к тому же
        // окну, а не вторая настройка.
        dictRootRow = addMenuRow(getString(R.string.dict_title), dictRootHint()) {
            act.startActivity(Intent(act, DictActivity::class.java))
        }
        // Автопроверку обновлений держим флажком «включено / не включено»: у
        // незрячего одна галочка понятнее двух слов «Автоматически / Вручную»,
        // которые ещё надо различать на слух. Кнопка ручной проверки работает
        // всегда, независимо от флажка. 25.12.2026 (просьба Сержа): галочка
        // переставлена СРАЗУ НАД кнопку «Проверить обновление» — раньше она была
        // первой строкой раздела, а кнопка в самом низу, и на слух две разные
        // двери к одному делу гуляли по экрану врозь.
        addCheck(R.string.update_auto_check, UpdateFlow.KEY_AUTO, UpdateFlow.isAuto(act))
        addButton(getString(R.string.update_check)) { UpdateFlow.manual(act) }
        addButton(getString(R.string.diag_send)) { sendDiagLog() }
        addButton(getString(R.string.diag_clear)) {
            Diag.clear(act)
            toast(getString(R.string.log_cleared))
        }
        // msg3907: «О программе» отсюда убрано — теперь это строка корня
        // настроек (showMenu). msg3903: отдельный пункт «Связаться с
        // разработчиком» тоже убран — вход в группу один, кнопкой внутри
        // «О программе», ссылка живёт в AuthorContact.
    }

    private fun content(): LinearLayout = binding.content

    private fun lp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** Экран раздела начинается сверху (ScrollView мог остаться прокрученным). */
    private fun scrollTop() {
        (content().parent as? ScrollView)?.scrollTo(0, 0)
    }

    /** После смены экрана фокус TalkBack — на первом элементе, а не в пустоте.
     *  С паузой 350 мс (TabNav.refocusAfterRebuild): без неё TalkBack после
     *  перерисовки роняет фокус на нижние вкладки (0.3.55). */
    private fun focusFirst() {
        TabNav.refocusAfterRebuild(binding.content)
    }

    /** msg1468: возврат из раздела — фокус на строку этого раздела, а не на
     *  первый «Голос». Строки-разделы лежат в content в порядке Group.values(),
     *  поэтому раздел = дочерний элемент с его индексом. Пауза — как в focusFirst. */
    private fun focusGroupButton(g: Group) {
        val idx = Group.values().indexOf(g)
        val row = if (idx in 0 until content().childCount) content().getChildAt(idx) else null
        TabNav.refocusAfterRebuild(content(), row)
    }

    // ---------------- Работа в фоне (msg4476, окно «Не засыпать» — msg4709) ----------------

    /** Подсказка строки корня: состояние на момент открытия настроек. Спрашиваем
     *  систему каждый раз — состояние меняется в её окне, а не у нас.
     *
     *  Разрешение батареи и системные окна живут в [SleepGuard]: строка корня и
     *  окно «Не засыпать» должны спрашивать одно и то же одним кодом. */
    private fun bgHint(): String = getString(
        if (SleepGuard.ignoringBattery(act)) R.string.settings_bg_hint_on
        else R.string.settings_bg_hint_off
    )

    /** Подсказка к строке «Словарь произношения» в корне (29.10.2026): сколько
     *  правил и работает ли словарь сейчас. Включённость читаем из тех же prefs,
     *  что и сам словарь (`Dict.KEY_ON`, по умолчанию ВЫКЛЮЧЕН) — выключенный
     *  словарь молча ничего не заменяет, и человек ищет причину не там. */
    private fun dictRootHint(): String {
        val n = Dict.load(act).size
        val on = act.getSharedPreferences("reader", android.content.Context.MODE_PRIVATE)
            .getBoolean(Dict.KEY_ON, false)
        return if (on) getString(R.string.settings_dict_hint, n)
        else getString(R.string.settings_dict_hint_off, n)
    }

    /** Подсказка-пояснение в начале раздела. Обычный текст без роли кнопки:
     *  TalkBack читает его целиком, когда фокус встаёт на первый элемент. */
    private fun addHint(text: String) {
        content().addView(TextView(act).apply {
            this.text = text
            textSize = 15f
            setTextColor(Palette.DIM)
            setLineSpacing(0f, 1.1f)
            setPadding(0, dp(2), 0, dp(10))
        })
    }

    /** Заголовок группы строк внутри длинного раздела (msg5685). От подсказки
     *  отличается на слух и на вид: подсказка серая и мелкая, заголовок — крупнее,
     *  светлее и жирный. Роль кнопки не даём (это не действие), поэтому TalkBack
     *  читает его как текст и он служит картой: слышно, где кончилась одна группа
     *  строк и началась другая.
     *
     *  0.4.83 (msg7007): помечаем настоящим заголовком для диктора. Тогда
     *  TalkBack умеет перескакивать по заголовкам, и раздел «Чтение» с шестью
     *  группами читается прыжками, а не свайпами через все строки. Фокусируемым
     *  его делаем нарочно (как заголовки в разметке): без этого остановки на нём
     *  при обычном обходе не было. */
    private fun addHeading(text: String) {
        val tv = TextView(act).apply {
            this.text = text
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Palette.INK)
            setPadding(0, dp(12), 0, dp(4))
            isFocusable = true
            ViewCompat.setScreenReaderFocusable(this, true)
        }
        ViewCompat.setAccessibilityHeading(tv, true)
        content().addView(tv)
    }

    /** Галочка с готовым текстом — нужна конструктору читалки (msg5220): строка
     *  называется действием кнопки, а оно меняется долгим нажатием в читалке,
     *  поэтому текст приходит строкой и обновляется в [refreshRows]. */
    private fun addCheckText(text: CharSequence, key: String, def: Boolean): SwitchCompat {
        val cb = SwitchCompat(act).apply {
            this.text = text
            textSize = 17f
            isChecked = prefs.getBoolean(key, def)
            isClickable = true
            setOnCheckedChangeListener { _, checked ->
                prefs.edit { putBoolean(key, checked) }
            }
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        content().addView(cb)
        return cb
    }

    /** Флажок-строка: текст в одну или две строки (подсказка — второй строкой того
     *  же пункта, как у строк-разделов, см. addMenuRow), состояние — из prefs. */
    private fun switchRow(
        title: String,
        hintRes: Int,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ): SwitchCompat {
        val box = SwitchCompat(act).apply {
            text = if (hintRes == 0) title else SpannableStringBuilder().apply {
                append(title)
                append("\n")
                val hintStart = length
                append(getString(hintRes))
                setSpan(RelativeSizeSpan(0.76f), hintStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(Palette.DIM), hintStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            textSize = 17f
            isChecked = checked
            isClickable = true
            setOnCheckedChangeListener { _, on -> onChange(on) }
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        content().addView(box)
        return box
    }

    /** [onChange] — для галочек, которые надо не только запомнить, но и применить
     *  сразу: тихий поток живёт в движке, а не в prefs (msg5067). Параметр
     *  последний, поэтому трейлинг-лямбда попадает в него, а не в [def]. */
    private fun addCheck(
        titleRes: Int,
        key: String,
        def: Boolean,
        hintRes: Int = 0,
        persist: Boolean = true,
        onChange: ((Boolean) -> Unit)? = null,
    ): SwitchCompat = switchRow(getString(titleRes), hintRes, prefs.getBoolean(key, def)) { on ->
        if (persist) prefs.edit { putBoolean(key, on) }
        onChange?.invoke(on)
    }

    /** 20.12.2026 (просьба Сержа): одна галочка вместо нескольких настроек на один
     *  вопрос. Состояние — «хотя бы одна из прежних включена», переключение пишет
     *  ВСЕ ключи разом. Так прежний набор человека не теряется при первом же
     *  входе в раздел, а чтение продолжает спрашивать свои ключи на месте, без
     *  второй правки. Никаких чужих строк при этом не перерисовывается — галочка
     *  говорит только «включено» или «выключено». */
    private fun addCheckMulti(
        titleRes: Int,
        keys: List<String>,
        def: Boolean,
        hintRes: Int = 0,
    ): SwitchCompat = switchRow(getString(titleRes), hintRes, keys.any { prefs.getBoolean(it, def) }) { on ->
        prefs.edit { keys.forEach { putBoolean(it, on) } }
        Diag.log(act, "ui", "«${getString(titleRes)}»: ${if (on) "включено" else "выключено"}, ключей ${keys.size}")
    }

    /** В журнал — и что выбрано, и что вышло на самом деле: если чтение сейчас не
     *  идёт, поток остаётся выключенным до его начала, и это видно из строки.
     *  (Переехало из окна «Не засыпать» вместе с галочкой, msg5067.) */
    private fun logSilence(on: Boolean) {
        Diag.log(
            act, "power",
            "«Чтение»: тихий поток ${if (on) "включён" else "выключен"} галочкой; " +
                "сейчас ${if (SilentKeepAlive.isOn) "идёт" else "не идёт"} " +
                "(в голосовом чтении держится сам — иначе медиа-кнопки уходят движку)"
        )
    }

    /** Кнопка-строка с резюме значения справа-снизу. Клик открывает диалог. */
    private fun addValueButton(onClick: () -> Unit): Button =
        addButton("", onClick).also(::asPlainText)

    private fun addButton(label: String, onClick: () -> Unit): Button {
        val b = Button(act).apply {
            text = label
            textSize = 17f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onClick() }
            ripple(this)
        }
        content().addView(b, lp().apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })
        return b
    }

    /** Строка-раздел главного экрана (msg721): название + статичная подсказка второй
     *  строкой, приглушённым серым. Подсказка — постоянный текст, не резюме состояния,
     *  поэтому msg528 (убрать резюме «что настроено») не нарушен. */
    private fun addGroupButton(g: Group) {
        addMenuRow(getString(g.titleRes), getString(g.hintRes)) { openGroup(g) }
    }

    /** Та же строка, но для пункта, у которого нет раздела-`Group` (msg3907):
     *  «О программе» открывает отдельное окно, а не список настроек, но в корне
     *  должно выглядеть как остальные строки — с подсказкой.
     *
     *  [onClick] получает саму строку (msg5730): действие, меняющее соседние
     *  галочки, проговаривает результат на своей строке — она не пересобирается
     *  и фокус с неё не сходит. Кому строка не нужна, просто не берет параметр. */
    private fun addMenuRow(title: String, hint: String, onClick: (Button) -> Unit): Button {
        val b = Button(act).apply {
            text = valueLine(title, hint)
            textSize = 17f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick(this) }
            ripple(this)
        }
        asPlainText(b)
        content().addView(b, lp().apply {
            topMargin = dp(2)
            bottomMargin = dp(2)
        })
        return b
    }

    /**
     * Строка настроек не должна озвучиваться как «…, кнопка»: здесь каждый пункт
     * и так очевидно нажимаемый, а слово-роль TalkBack добавляет по классу узла
     * (Button). Сообщаем класс TextView — как у нижних вкладок (#60): текст и
     * подпись читаются, роль «кнопка» не произносится, двойной тап и фокус
     * сохраняются.
     */
    private fun asPlainText(b: Button) {
        b.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.TextView"
            }
        }
    }

    /** Рябь при касании на строке-кнопке (единый вид). */
    private fun ripple(v: View) {
        val tv = android.util.TypedValue()
        if (act.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            v.setBackgroundResource(tv.resourceId)
        }
    }

    /** Значение настройки второй строкой: название обычным, значение мельче и серым. */
    private fun valueLine(title: String, value: String): CharSequence =
        SpannableStringBuilder().apply {
            append(title)
            append("\n")
            val start = length
            append(value)
            setSpan(RelativeSizeSpan(0.76f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(Palette.DIM), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

    /** Обновить тексты строк-резюме (стартовый экран, шаг, папка, сортировка). */
    private fun refreshRows() {
        // 24.10.2026, вечер: строка «Каким способом читаю» снова в опытных
        // настройках ([buildExperimentalGroup]), а у галочки «Читать файлами» в
        // подразделе «Альтернативное чтение» — обычная подсказка. Прежде ответ
        // [ReadingMode] стоял второй строкой у галочки: Серж попросил убрать его из
        // настроек — «эту настройку надо занести в скрытые».
        val modeNow = ReadingMode.short(act)
        // 29.10.2026: строк движков здесь больше нет — папка «Движки» убрана,
        // способ чтения выбирают руками в наборе «Голос» ([ReadWay]).
        altModeRow?.text = valueLine("Каким способом читаю", modeNow)
        // 30.10.2026: строк «где держать читаемое предложение» и «размер текста»
        // больше нет — первой нет вовсе, а вторую заменил ползунок ([addFontSlider]),
        // который держит своё значение сам.
        // Строки раздела «Внешний вид»: подпись — выбранный вариант словами.
        selColorRow?.text = valueLine(
            getString(R.string.sel_color_title),
            getString(SelColor.labelRes(SelColor.value(act))),
        )
        btnColorRow?.text = valueLine(
            getString(R.string.btn_color_title),
            getString(BtnColor.labelRes(BtnColor.value(act))),
        )
        // 12.11.2026: что писать в строке места — подпись называет выбранный
        // вариант словами, чтобы по строке было слышно, что выбор сработал.
        placeLineRow?.text = valueLine(
            getString(R.string.place_line_title),
            getString(PlaceLine.labelRes(PlaceLine.value(act))),
        )
        // Экспериментальные настройки (06.10.2026): две строки-значения. Текст
        // переписываем на месте — тогда после выбора в диалоге фокус диктора
        // остаётся на той же строке (жалоба Сержа: «фокус куда-то улетел»).
        experimentDepthRow?.text = valueLine(
            "Заготовок впрок",
            // 07.10.2026: запас считается знаками — показываем и их, иначе
            // «2» ничего не говорит о том, сколько звука впереди.
            "${ExpertPrefs.prefetch(act)} (около ${ExpertPrefs.prefetchChars(ExpertPrefs.prefetch(act))} знаков)",
        )
        // 24.10.2026: строки срока ожидания больше нет (Серж: «Да строка убираем»).
        netRetriesRow?.text = valueLine(getString(R.string.net_retries_title), netRetriesLabel())
        experimentOneRow?.text = valueLine(
            "По одной фразе",
            getString(
                when (ExpertPrefs.onePhrase(act)) {
                    ExpertPrefs.ONE_ALWAYS -> R.string.experiment_one_always
                    ExpertPrefs.ONE_NEVER -> R.string.experiment_one_never
                    else -> R.string.experiment_one_auto
                }
            ),
        )
        // 08.10.2026: галочку «Прежний порядок чтения» в [refreshRows] НЕ трогаем:
        // она ставится при сборке раздела из настроек, а программное переключение
        // дёрнуло бы слушателя и заставило окно объявлять смену режима на ровном
        // месте.
        // msg5730: резюме строки размера текста — выбранное значение. Строки
        // может и не быть в этом разделе (тогда ссылка с прошлой сборки мертва,
        // это безвредно).
        // 30.10.2026: строки нет — размер показывает ползунок в «Чтении».

        val startLast = prefs.getString(MainActivity.KEY_START, MainActivity.START_LAST) == MainActivity.START_LAST
        startRow?.text = valueLine(
            getString(R.string.start_screen_title),
            if (startLast) getString(R.string.start_screen_last) else getString(R.string.start_screen_library)
        )

        val exitLibrary = prefs.getString(MainActivity.KEY_EXIT, MainActivity.EXIT_LIBRARY) == MainActivity.EXIT_LIBRARY
        exitRow?.text = valueLine(
            getString(R.string.exit_title),
            if (exitLibrary) getString(R.string.exit_library) else getString(R.string.exit_desktop)
        )

        playLongRow?.text = valueLine(
            getString(R.string.play_long_title),
            getString(
                if (prefs.getString(MainActivity.KEY_PLAY_LONG, MainActivity.PLAY_LONG_SLEEP) == MainActivity.PLAY_LONG_OFF)
                    R.string.play_long_off else R.string.play_long_sleep
            )
        )

        val tree = treeUri()
        folderRow?.text = valueLine(
            getString(R.string.folder_title),
            if (tree == null) getString(R.string.folder_none) else folderLabel(tree.toUri())
        )
        allFilesRow?.visibility = if (AllFiles.granted(act)) View.GONE else View.VISIBLE
        val extraN = ScanFolders.list(act).size
        scanFoldersRow?.text = valueLine(
            getString(R.string.scan_folders_title),
            if (extraN == 0) getString(R.string.scan_folders_none)
            else act.qtyPlural(R.plurals.scan_folders_count, extraN)
                + if (!AllFiles.granted(act)) " " + getString(R.string.scan_folders_off) else ""
        )

        dlFormatRow?.text = valueLine(
            getString(R.string.dl_format_title),
            OPDS_READABLE_FORMATS.firstOrNull { it.first == dlFormatKey() }?.second ?: "FB2"
        )

        gestureRightRow?.text = valueLine(
            getString(R.string.gesture_right_title),
            gestureLabel(prefs.getString(MainActivity.KEY_GESTURE_RIGHT, MainActivity.G_NEXT_HEADER))
        )
        gestureLeftRow?.text = valueLine(
            getString(R.string.gesture_left_title),
            gestureLabel(prefs.getString(MainActivity.KEY_GESTURE_LEFT, MainActivity.G_PREV_HEADER))
        )
        // msg5266: восемь строк действий кнопок читалки — значение следует выбору.
        for (r in buttonActionRows) r.button.text = actionRowText(r)
        // msg5234: прыжок — числа показываем словами («15 предложений»).
        jumpFwdRow?.text = jumpRowText(R.string.jump_fwd_title, MainActivity.KEY_JUMP_FWD)
        jumpBackRow?.text = jumpRowText(R.string.jump_back_title, MainActivity.KEY_JUMP_BACK)

        headsetPrevRow?.text = valueLine(
            getString(R.string.headset_prev_title),
            headsetLabel(
                prefs.getString(MainActivity.KEY_HS_PREV, MainActivity.HS_SENTENCE),
                MainActivity.KEY_HS_PREV,
            )
        )
        headsetNextRow?.text = valueLine(
            getString(R.string.headset_next_title),
            headsetLabel(
                prefs.getString(MainActivity.KEY_HS_NEXT, MainActivity.HS_SENTENCE),
                MainActivity.KEY_HS_NEXT,
            )
        )
        // #75: движок, язык и голос — строки общего набора (тот же код, что в
        // панели читалки). Раздела «Голос» на экране нет — набору нечего
        // перерисовывать, но вызов дешёвый и без ветвлений.
        voicePicker?.refresh()
        afterCallRow?.text = valueLine(getString(R.string.after_call_title), afterCallLabel())
        startRewindRow?.text = valueLine(getString(R.string.start_rewind_title), startRewindLabel())
        // 30.09.2026: строка-выбор раздела «Чтение». Галочки «останавливать
        // чтение» и «долистал сам» состояние держат сами — им резюме не нужно.
        // 20.12.2026: строка «Читать сразу, когда выбрал место» стала галочкой —
        // резюме ей не нужно, состояние говорит сам переключатель.
        // 29.10.2026: строка «Пауза между предложениями» живёт в наборе «Голос».
        // 30.09.2026: «Уровень этого звука: <значение>».
        silentLevelRow?.text = valueLine(getString(R.string.silent_level_title), silentLevelLabel())
        readerBarsRow?.text = valueLine(
            getString(R.string.reader_bars_title),
            getString(R.string.reader_bars_now, readerBarsLabel()),
        )
        // 15.10.2026: «Разбор книги» — подсказка строки называет выбранный режим,
        // поэтому переписываем её вместе с остальными строками-резюме: после
        // выбора в диалоге человек слышит новый режим на той же строке.
        parseModeRow?.text = valueLine(
            getString(R.string.settings_parse_title),
            getString(R.string.settings_parse_hint, parseModeLabel(ParsePrefs.mode(act)))
        )

        val hiddenTabs = LibraryActivity.tabsHidden(prefs)
        for ((mode, b) in tabRowButtons) {
            // 20.12.2026 (просьба Сержа): раньше строка звучала «ЧИТАЮ / ПОКАЗАНА» —
            // состояние словом без существительного, непонятно, что именно показано.
            // Теперь названо, о чём речь: «Вкладка „Читаю“ / видна».
            b.text = valueLine(
                getString(R.string.lib_tab_row, getString(LibraryActivity.tabLabelRes(mode))),
                getString(if (mode in hiddenTabs) R.string.lib_tabs_hidden else R.string.lib_tabs_visible)
            )
        }

        // 0.4.86 (msg7026): строка «Что показывать в книге» — состояние числом:
        // по ней слышно, что часть элементов убрана, не заходя внутрь.
        val hiddenUi = hiddenReaderUiCount()
        showGroupRow?.text = valueLine(
            getString(R.string.show_group_title),
            if (hiddenUi == 0) getString(R.string.show_group_all)
            else getString(R.string.show_group_hidden, hiddenUi)
        )

        val dir = BackupStore.dirUri(act)
        backupDirRow?.text = valueLine(
            getString(R.string.backup_dir_title),
            if (dir == null) getString(R.string.backup_dir_none) else folderLabel(dir)
        )
        backupAutoRow?.text = backupAutoText()
        // 0.4.86 (msg7020): папка нужна только расписанию — копию можно создать
        // кнопкой и отправить в Telegram. Выключено расписание — строку прячем.
        backupDirRow?.visibility =
            if (backupAutoOff()) android.view.View.GONE else android.view.View.VISIBLE
        // msg6046…6078: место синхронизации и след последнего прогона.
        // 28.09.2026: строки про Яндекс и Google больше не висят обе — показываем
        // выбранное место, а в состоянии честно называем, куда идёт файл.
        syncPlaceRow?.text = syncPlaceLabel()
        syncAccountRow?.text = syncAccountLabel()
        // Состояние говорим только когда есть о чём: место не выбрано или вход
        // потерян. Иначе строки выше уже назвали и место, и вход.
        syncStateRow?.let { row ->
            val trouble = SyncStore.trouble(act)
            if (trouble == null) {
                row.visibility = android.view.View.GONE
            } else {
                row.visibility = android.view.View.VISIBLE
                row.text = trouble
            }
        }
        booksRow?.text = booksLabel()
        syncLastRow?.text = valueLine(
            getString(R.string.sync_last_title),
            SyncStore.lastResult(act) ?: getString(R.string.sync_last_never)
        )

        cacheRow?.text = cacheText()

    }

    // ---------------- «После звонка» (#98) и пауза при наушниках (#99) ----------------

    private fun afterCallMode(): String =
        prefs.getString(MainActivity.KEY_AFTER_CALL, MainActivity.AFTER_CALL_STOP)
            ?: MainActivity.AFTER_CALL_STOP

    /** Значение строки «После звонка»: либо «Остановиться», либо «Продолжить…» —
     *  с какого места. Общая на оба прежних случая (30.09.2026). */
    private fun afterCallLabel(): String {
        if (afterCallMode() != MainActivity.AFTER_CALL_CONTINUE) {
            return getString(R.string.after_call_stop)
        }
        return getString(when (
            prefs.getString(MainActivity.KEY_AFTER_CALL_REWIND, MainActivity.AFTER_CALL_REWIND_5)
                ?: MainActivity.AFTER_CALL_REWIND_5
        ) {
            MainActivity.AFTER_CALL_REWIND_NONE -> R.string.after_call_go_same
            MainActivity.AFTER_CALL_REWIND_2 -> R.string.after_call_go_2
            MainActivity.AFTER_CALL_REWIND_10 -> R.string.after_call_go_10
            else -> R.string.after_call_go_5
        })
    }

    private fun hasPhonePerm(): Boolean =
        checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** Выбор «После звонка» (30.09.2026): один список — остановиться или
     *  продолжить, и если продолжить, то с какого места. Прежде это были две
     *  строки: режим и отдельно откат, — и человек читал про откат даже тогда,
     *  когда стояло «Остановиться» (Серж: «что если всё это в одной строчке
     *  повыбирать»). Любой вариант с «Продолжить» требует разрешения «Телефон»
     *  (READ_PHONE_STATE) — просим его здесь, один раз. */
    private fun pickAfterCallMode() {
        val rewinds = arrayOf(
            MainActivity.AFTER_CALL_REWIND_NONE,
            MainActivity.AFTER_CALL_REWIND_2,
            MainActivity.AFTER_CALL_REWIND_5,
            MainActivity.AFTER_CALL_REWIND_10,
        )
        val cur = if (afterCallMode() != MainActivity.AFTER_CALL_CONTINUE) {
            0
        } else {
            val saved = prefs.getString(
                MainActivity.KEY_AFTER_CALL_REWIND, MainActivity.AFTER_CALL_REWIND_5
            )
            (rewinds.indexOf(saved).takeIf { it >= 0 } ?: 2) + 1
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.after_call_dialog)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.after_call_stop),
                    getString(R.string.after_call_go_same),
                    getString(R.string.after_call_go_2),
                    getString(R.string.after_call_go_5),
                    getString(R.string.after_call_go_10),
                ),
                cur,
            ) { d, which ->
                if (which > 0 && !hasPhonePerm()) {
                    d.dismiss()
                    act.requestCallPermission(rewinds[which - 1])
                    return@setSingleChoiceItems
                }
                prefs.edit {
                    if (which == 0) {
                        putString(MainActivity.KEY_AFTER_CALL, MainActivity.AFTER_CALL_STOP)
                    } else {
                        putString(MainActivity.KEY_AFTER_CALL, MainActivity.AFTER_CALL_CONTINUE)
                        putString(MainActivity.KEY_AFTER_CALL_REWIND, rewinds[which - 1])
                    }
                }
                Diag.log(act, "reading", "«Чтение»: после звонка — ${afterCallLabel()}")
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    // ---------------- «Отступать назад при старте» (msg2093) ----------------

    /** Выбор отката при старте: выключено / 2 / 5 предложений. */
    private fun pickStartRewind() {
        val values = arrayOf(
            MainActivity.START_REWIND_NONE,
            MainActivity.START_REWIND_2,
            MainActivity.START_REWIND_5,
        )
        val cur = values.indexOf(
            prefs.getString(MainActivity.KEY_START_REWIND, MainActivity.START_REWIND_NONE)
        ).coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.start_rewind_dialog)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.start_rewind_none),
                    getString(R.string.start_rewind_2),
                    getString(R.string.start_rewind_5),
                ),
                cur,
            ) { d, which ->
                prefs.edit { putString(MainActivity.KEY_START_REWIND, values[which]) }
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Название выбранного отката при старте — для строки-резюме. */
    private fun startRewindLabel(): String = getString(when (
        prefs.getString(MainActivity.KEY_START_REWIND, MainActivity.START_REWIND_NONE)
            ?: MainActivity.START_REWIND_NONE
    ) {
        MainActivity.START_REWIND_NONE -> R.string.start_rewind_none
        MainActivity.START_REWIND_2 -> R.string.start_rewind_2
        else -> R.string.start_rewind_5
    })

    // 30.10.2026: выбор «где держать читаемое предложение» (сверху / по центру) и
    // его функция-резюме удалены вместе со строкой — см. [buildReadingGroup].

    /** 24.10.2026: число повторов запроса к сетевому голосу (1…10), как
     *  «Retry count, if error downloading» у @Voice. 1 — одна попытка, как было. */
    private fun pickNetRetries() {
        val cur = prefs.getInt(MainActivity.KEY_NET_RETRIES, 1).coerceIn(1, 10)
        val labels = (1..10).map { n ->
            if (n == 1) "1 — без повторов" else "$n"
        }.toTypedArray()
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.net_retries_title)
            .setSingleChoiceItems(labels, cur - 1) { d, which ->
                val n = which + 1
                prefs.edit { putInt(MainActivity.KEY_NET_RETRIES, n) }
                MainActivity.active?.player?.retries = n
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    // 29.10.2026: выбор «Пауза между предложениями» переехал в набор «Голос»
    // (VoicePicker.pickPauseKeep) — там же, где выбирают способ чтения «файлами».
    // Здесь его нет: одна настройка живёт в одном месте.

    private fun netRetriesLabel(): String {
        val n = prefs.getInt(MainActivity.KEY_NET_RETRIES, 1).coerceIn(1, 10)
        return if (n == 1) "1 — без повторов" else "$n"
    }

    // ---------------- Тихий поток: громкость (30.09.2026) ----------------

    /** Порядок уровней тихого потока: 1 — младший разряд (ухо не слышит),
     *  дальше громче (см. SilentKeepAlive.LEVELS). */
    private val silentLevels = intArrayOf(1, 2, 3, 4, 5)

    private fun pickSilentLevel() {
        val cur = prefs.getInt(
            MainActivity.KEY_SILENT_LEVEL, MainActivity.SILENT_LEVEL_DEFAULT
        ).let { v -> silentLevels.indexOf(v).takeIf { it >= 0 } ?: 0 }
        val labels = arrayOf(
            getString(R.string.silent_level_1),
            getString(R.string.silent_level_2),
            getString(R.string.silent_level_3),
            getString(R.string.silent_level_4),
            getString(R.string.silent_level_5),
        )
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.silent_level_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                val lvl = silentLevels[which]
                prefs.edit { putInt(MainActivity.KEY_SILENT_LEVEL, lvl) }
                // Поток уже идёт — пересобираем его с новой амплитудой на ходу:
                // человек слушает гарнитуру и сразу слышит, помогло ли.
                SilentKeepAlive.levelChanged(act)
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Название выбранного уровня — для строки-резюме. */
    private fun silentLevelLabel(): String = getString(
        when (prefs.getInt(MainActivity.KEY_SILENT_LEVEL, MainActivity.SILENT_LEVEL_DEFAULT)) {
            2 -> R.string.silent_level_2
            3 -> R.string.silent_level_3
            4 -> R.string.silent_level_4
            5 -> R.string.silent_level_5
            else -> R.string.silent_level_1
        }
    )

    // ---------------- «Системные кнопки» (msg5931) ----------------
    // Та же механика: касание переводит на следующее состояние по кругу, текст
    // правится НА МЕСТЕ (msg5005). Дополнительно проговариваем подсказку о том,
    // как панель вернуть: для скрытых состояний это не мелочь, а единственный
    // способ узнать про смахивание от нижнего края, если человек его не знает.

    /** Порядок перебора: показывать → во время чтения → пока открыта книга. */
    private val readerBarsValues = intArrayOf(
        MainActivity.BARS_SHOW,
        MainActivity.BARS_HIDE_READING,
        MainActivity.BARS_HIDE_BOOK,
    )

    private fun readerBarsMode(): Int = prefs.getInt(
        MainActivity.KEY_READER_BARS, MainActivity.BARS_SHOW
    ).takeIf { it in readerBarsValues } ?: MainActivity.BARS_SHOW

    private fun readerBarsLabel(): String = getString(
        when (readerBarsMode()) {
            MainActivity.BARS_HIDE_READING -> R.string.reader_bars_reading
            MainActivity.BARS_HIDE_BOOK -> R.string.reader_bars_book
            else -> R.string.reader_bars_show
        }
    )

    /** Подсказка о возврате панели — своя на каждое скрытое состояние (для
     *  «показывать» её нет: возвращать нечего). */
    private fun readerBarsHint(): String? = when (readerBarsMode()) {
        MainActivity.BARS_HIDE_READING -> getString(R.string.reader_bars_hint_reading)
        MainActivity.BARS_HIDE_BOOK -> getString(R.string.reader_bars_hint_book)
        else -> null
    }

    // 20.12.2026 (просьба Сержа): кнопка-цикл cycleReaderBars убрана — три способа
    // теперь выбираются в подразделе openBarsSub, где текущий помечен радиодоткой.

    // 30.09.2026: отдельного окна «На сколько отмотать после звонка» больше нет —
    // откат выбирается в общем списке строки «После звонка» (pickAfterCallMode).

    // ---------------- Вкладки Библиотеки (#97) ----------------

    /** Диалог одной вкладки: показать/скрыть, передвинуть выше/ниже.
     *
     *  30.09.2026 (вопрос Сержа: «есть опция убрать вкладку „Все“ — её убрать
     *  нельзя, тогда для чего там кнопка убрать?»): пункт «Скрыть» показываем
     *  ТОЛЬКО когда скрыть и правда можно. Прежде он был в меню всегда, а после
     *  нажатия отвечал отказом — «вкладку „Все“ скрыть нельзя», «эта вкладка
     *  сейчас открыта», «нельзя скрыть последнюю видимую». Предлагать то, чего
     *  сделать нельзя, — хуже, чем не предлагать: человек тратит касание и
     *  слышит отказ. Правила остались те же, просто теперь о них не узнаёшь
     *  нажатием:
     *   - «Все» не скрывается никогда (её нет в списке скрываемых);
     *   - открытую сейчас вкладку прячем только после перехода на другую;
     *   - последнюю видимую (кроме «Все») тоже не прячем — иначе полка
     *     осталась бы без единого фильтра. */
    private fun tabActions(mode: Int) {
        val items = ArrayList<String>()
        val acts = ArrayList<Int>() // 0 — выше, 1 — ниже, 2 — показать/скрыть
        val order = LibraryActivity.tabsOrder(prefs)
        val hiddenSet = LibraryActivity.tabsHidden(prefs)
        val hidden = mode in hiddenSet
        if (hidden) {
            items.add(getString(R.string.lib_tabs_show))
            acts.add(2)
        } else {
            val pos = order.indexOf(mode)
            if (pos > 0) {
                items.add(getString(R.string.lib_tabs_up))
                acts.add(0)
            }
            if (pos >= 0 && pos < order.size - 1) {
                items.add(getString(R.string.lib_tabs_down))
                acts.add(1)
            }
            val visibleNonAll = order.count { it !in hiddenSet && it != LibraryActivity.FILTER_ALL }
            // 29.10.2026: открытую вкладку тоже можно спрятать — библиотека после
            // этого встанет на «Все» (см. [LibraryActivity.forgetActiveFilter]).
            val canHide = mode != LibraryActivity.FILTER_ALL && visibleNonAll > 1
            if (canHide) {
                items.add(getString(R.string.lib_tabs_hide))
                acts.add(2)
            }
        }
        // Менять нечего (например, в порядке всего одна вкладка): молчание хуже
        // короткой фразы — человек нажал и ждёт ответа.
        if (items.isEmpty()) {
            toast(getString(R.string.lib_tabs_nothing))
            return
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(getString(R.string.lib_tabs_dialog, getString(LibraryActivity.tabLabelRes(mode))))
            .setItems(items.toTypedArray()) { d, which ->
                when (acts[which]) {
                    0 -> moveTab(mode, -1)
                    1 -> moveTab(mode, 1)
                    else -> toggleTabVisible(mode)
                }
                d.dismiss()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun toggleTabVisible(mode: Int) {
        val order = LibraryActivity.tabsOrder(prefs)
        val hidden = LibraryActivity.tabsHidden(prefs).toMutableSet()
        if (mode in hidden) {
            hidden.remove(mode)
        } else {
            if (mode == LibraryActivity.FILTER_ALL) {
                toast(getString(R.string.lib_tabs_cannot_all))
                return
            }
            val visibleNonAll = order.filter { it !in hidden && it != LibraryActivity.FILTER_ALL }
            if (visibleNonAll.size <= 1) {
                toast(getString(R.string.lib_tabs_cannot_last))
                return
            }
            if (mode == LibraryActivity.activeFilterMode) {
                LibraryActivity.forgetActiveFilter(prefs)
            }
            hidden.add(mode)
        }
        LibraryActivity.saveTabs(prefs, order, hidden)
        refreshRows()
    }

    private fun moveTab(mode: Int, dir: Int) {
        val order = LibraryActivity.tabsOrder(prefs).toMutableList()
        val i = order.indexOf(mode)
        val j = i + dir
        if (i < 0 || j < 0 || j >= order.size) return
        val t = order[i]
        order[i] = order[j]
        order[j] = t
        LibraryActivity.saveTabs(prefs, order, LibraryActivity.tabsHidden(prefs))
        openGroup(Group.LIBRARY, announce = false)
        tabRowButtons.firstOrNull { it.first == mode }?.second?.let { row ->
            TabNav.refocusAfterRebuild(content(), row)
        }
    }

    private fun resetTabs() {
        LibraryActivity.saveTabs(prefs, LibraryActivity.TAB_MODES.toList(), emptySet())
        toast(getString(R.string.lib_tabs_reset_done))
        openGroup(Group.LIBRARY, announce = false)
        resetTabsRow?.let { TabNav.refocusAfterRebuild(content(), it) }
    }

    // ---------------- Резервная копия и восстановление (#100) ----------------

    /** Ручное создание: два блока галочками, файл уходит системным Share. */
    // 30.09.2026: окно «Что включить в копию» убрано — createBackupDialog()
    // заменён прямым вызовом runBackupCreate(true, true) в openBackupSub().

    private fun runBackupCreate(includeSettings: Boolean, includeBooks: Boolean) {
        Thread {
            val ctx = act.applicationContext
            val bytes = BackupStore.build(ctx, includeSettings, includeBooks)
            val f = writeBackupShareFile(ctx, bytes)
            // 0.3.44 (msg1088): ручная копия тоже ложится в выбранную папку копий,
            // если она выбрана и разрешает запись. Отмена меню «Поделиться» не
            // теряет копию — она уже в папке. writeAutoFile полностью в runCatching.
            val folderWasOn = BackupStore.dirUri(ctx) != null
            val folderDoc = if (folderWasOn) BackupStore.writeAutoFile(ctx, bytes) else null
            runOnUiThread {
                if (folderDoc != null) {
                    toast(getString(R.string.backup_folder_copied))
                    Vibra.confirm(act)
                } else if (folderWasOn) {
                    // папка выбрана, но запись не удалась (напр. MixPlorer) —
                    // молча не бросаем: подсказываем и всё равно даём отправить.
                    toast(getString(R.string.backup_folder_copy_fail))
                }
                if (f == null) toast(getString(R.string.backup_create_fail))
                else shareBackupFile(f)
            }
        }.start()
    }

    /** Временный файл копии во внутреннем хранилище (FileProvider отдаёт его
     *  наружу; путь files-path покрывает filesDir). Старые темпы подчищаем. */
    private fun writeBackupShareFile(ctx: Context, bytes: ByteArray): File? {
        return try {
            val dir = ctx.filesDir
            dir.listFiles()?.forEach {
                if (it.name.startsWith("BookVoice_") && it.name.endsWith(".bvbak")) {
                    it.delete()
                }
            }
            val f = File(dir, BackupStore.filename(System.currentTimeMillis()))
            f.writeBytes(bytes)
            f
        } catch (_: Exception) {
            null
        }
    }

    private fun shareBackupFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(act, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.backup_create)))
        } catch (e: Exception) {
            Diag.log(act, "app", "ошибка отправки копии: ${e.message}")
            toast(getString(R.string.backup_create_fail))
        }
    }

    private fun onBackupDirPicked(tree: Uri) {
        if (!persistFolder(tree, write = true) && AllFiles.resolveDir(act, tree) == null) {
            toast(getString(R.string.settings_folder_grant_error))
            return
        }
        prefs.edit { putString(BackupStore.KEY_DIR, tree.toString()) }
        refreshRows()
        probeBackupDir(tree)
    }

    // ---------------- Синхронизация (msg6046…6114) ----------------

    /** Строка «Куда синхронизировать»: выбранное место словами. */
    private fun syncPlaceLabel(): String {
        val where = when (SyncStore.kind(act)) {
            SyncStore.CLOUD_GOOGLE -> getString(R.string.google_title)
            SyncStore.CLOUD_YANDEX -> getString(R.string.yandex_title)
            SyncStore.CLOUD_WEBDAV -> getString(R.string.webdav_title)
            else -> getString(R.string.sync_place_folder)
        }
        return getString(R.string.sync_place_title) + ": " + where
    }

    /** Строка выбранного места: вход, проверка доступа или смена папки. */
    private fun syncAccountLabel(): String = when (SyncStore.kind(act)) {
        SyncStore.CLOUD_GOOGLE -> googleLabel()
        SyncStore.CLOUD_YANDEX -> yandexLabel()
        SyncStore.CLOUD_WEBDAV -> webdavLabel()
        else -> getString(R.string.sync_dir_title) + ": " + syncDirLabel()
    }

    /** Выбор места синхронизации: Google, Яндекс, свой сервер (WebDAV) или папка.
     *  Одного, не всех сразу: два облака разом — это две разные правды о месте
     *  чтения на одном телефоне.
     *
     *  24.12.2026, пункт 19 отчёта по настройкам (20.12.2026): раньше список собирался
     *  через `setItems`, а состояние ВШИВАЛОСЬ В ТЕКСТ пункта словом «выбрано». Ресурс
     *  `sync_place_mark` был записан как « — выбрано» с пробелом на начале, но Android
     *  снимает пробелы по краям значения строки — и к названию приклеивалось
     *  «облаке— выбрано»: диктор читал это одним словом, и непонятно было, где кончается
     *  имя пункта и начинается состояние.
     *  Теперь это `setSingleChoiceItems`: отметку на выбранном ставит система, и
     *  слово «выбрано» произносит сам диктор — тем же способом, что и радиостроки
     *  «Системных кнопок» (решение Сержа 20.12.2026 про `RadioButton`). */
    private fun syncPlaceAction() {
        val now = SyncStore.kind(act)
        val values = arrayOf(
            SyncStore.CLOUD_GOOGLE,
            SyncStore.CLOUD_YANDEX,
            SyncStore.CLOUD_WEBDAV,
            SyncStore.CLOUD_FOLDER,
        )
        val labels = arrayOf(
            getString(R.string.google_title),
            getString(R.string.yandex_title),
            getString(R.string.webdav_title),
            getString(R.string.sync_place_folder),
        )
        val idx = values.indexOf(now).coerceAtLeast(0)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sync_place_title)
            .setSingleChoiceItems(labels, idx) { d, which ->
                d.dismiss()
                val kind = values[which]
                SyncStore.setChosen(act, kind)
                Diag.log(act, "sync", "место синхронизации выбрано: $kind")
                refreshRows()
                // Выбрал облако, а входа нет — сразу предлагаем войти: иначе
                // человек нажмёт «Синхронизировать сейчас» и получит отказ.
                when {
                    kind == SyncStore.CLOUD_GOOGLE && !GoogleDrive.connected(act) -> googleAction()
                    kind == SyncStore.CLOUD_YANDEX && !YandexDisk.connected(act) -> yandexAction()
                    kind == SyncStore.CLOUD_WEBDAV && !WebDav.connected(act) -> webdavEditor()
                    kind == SyncStore.CLOUD_FOLDER && SyncStore.folderFor(act) == null -> pickSyncDir()
                }
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /** Действие строки выбранного места: вход или выход, проверка доступа, папка. */
    private fun syncAccountAction() {
        when (SyncStore.kind(act)) {
            SyncStore.CLOUD_GOOGLE -> googleAction()
            SyncStore.CLOUD_YANDEX -> yandexAction()
            SyncStore.CLOUD_WEBDAV -> webdavAction()
            else -> pickSyncDir()
        }
    }

    /** Строка «Яндекс.Диск» на экране: кто вошёл или предложение войти. */
    private fun yandexLabel(): String {
        val who = YandexDisk.user(act)
        val state = when {
            who != null -> getString(R.string.yandex_on, who)
            YandexDisk.connected(act) -> getString(R.string.yandex_on_plain)
            else -> getString(R.string.yandex_off_state)
        }
        return getString(R.string.yandex_title) + ": " + state
    }

    /** Вход в Яндекс или отказ от него. Пароль владелец вводит на странице
     *  Яндекса в своём браузере — через нас он не проходит и у нас не хранится;
     *  у нас остаётся только токен доступа. */
    private fun yandexAction() {
        if (YandexDisk.connected(act)) {
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.yandex_title)
                .setItems(arrayOf(getString(R.string.yandex_off))) { _, _ ->
                    YandexDisk.reset(act)
                    toast(getString(R.string.yandex_off_done))
                    refreshRows()
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
            return
        }
        toast(getString(R.string.yandex_opening))
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, YandexDisk.loginUrl(act).toUri()))
        }.onFailure {
            Diag.log(act, "sync", "не открылся браузер для входа в Яндекс: ${it.message}")
            toast(getString(R.string.yandex_no_browser))
        }
    }

    /** Строка «Google Диск»: кто вошёл или предложение войти. */
    private fun googleLabel(): String {
        val who = GoogleDrive.user(act)
        val state = if (who != null) getString(R.string.google_on, who)
        else getString(R.string.google_off_state)
        return getString(R.string.google_title) + ": " + state
    }

    /** Вход в Google или отказ от него (28.09.2026). Пароль владелец вводит в
     *  окне Google; у нас остаётся только имя аккаунта, а токен берётся молча и
     *  нигде не хранится. Там, где сервисов Google нет, так и говорим. */
    private fun googleAction() {
        if (!GoogleDrive.available(act)) {
            toast(getString(R.string.google_no_play))
            return
        }
        if (GoogleDrive.connected(act)) {
            MaterialAlertDialogBuilder(act)
                .setTitle(R.string.google_title)
                .setItems(
                    arrayOf(
                        getString(R.string.google_off),
                        getString(R.string.google_check),
                    )
                ) { _, which ->
                    if (which == 0) {
                        GoogleDrive.reset(act)
                        toast(getString(R.string.google_off_done))
                        refreshRows()
                    } else {
                        checkGoogle()
                    }
                }
                .setNegativeButton(R.string.toc_close, null)
                .show()
            return
        }
        toast(getString(R.string.google_opening))
        runCatching { startActivity(Intent(act, GoogleAuthActivity::class.java)) }
            .onFailure {
                Diag.log(act, "sync", "не открылось окно входа в Google: ${it.message}")
                toast(getString(R.string.google_login_fail))
            }
    }

    /** Проверка доступа к служебной папке: спрашиваем у Google список файлов.
     *  В сеть — из фонового потока, ответ говорим словами. */
    private fun checkGoogle() {
        toast(getString(R.string.google_check))
        Thread {
            val err = GoogleDrive.check(act)
            runOnUiThread {
                if (err == null) toast(getString(R.string.google_check_ok))
                else toast(getString(R.string.google_check_fail, err))
            }
        }.start()
    }

    // ---------------- Свой сервер по WebDAV (24.12.2026) ----------------
    //
    // Для тех, кто поднимает NextCloud или шару у себя и не хочет отдавать места
    // чтения чужому облаку. Строка устроена как яндексова: одно имя на экране,
    // внутри — три действия. Пароль не показывается ни здесь, ни в журнале: экран
    // читает диктор, а рядом с человеком бывают другие люди.

    /** Строка «Свой сервер»: адрес и имя входа словами. */
    private fun webdavLabel(): String = getString(R.string.webdav_title) + ": " +
        if (WebDav.connected(act)) WebDav.describe(act)
        else getString(R.string.webdav_off_state)

    /** Действие строки сервера: настроить, проверить или забыть. */
    private fun webdavAction() {
        val items = if (WebDav.connected(act)) {
            arrayOf(
                getString(R.string.webdav_edit),
                getString(R.string.webdav_check),
                getString(R.string.webdav_forget),
            )
        } else {
            arrayOf(getString(R.string.webdav_edit))
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.webdav_title)
            .setItems(items) { _, which ->
                when {
                    !WebDav.connected(act) -> webdavEditor()
                    which == 0 -> webdavEditor()
                    which == 1 -> checkWebDav()
                    else -> forgetWebDav()
                }
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    /**
     * Окно настроек сервера: адрес, имя, пароль.
     *
     * ПОЧЕМУ ВСЁ В ОДНОМ ОКНЕ. Три отдельных вопроса — это три окна и три
     * возврата; незрячий человек платит за это перечитыванием экрана. Здесь он
     * один раз проходит поля сверху вниз и жмёт «Сохранить».
     *
     * КАК СЕЙЧАС УСТРОЕН ПАРОЛЬ, и это его полная логика (24.12.2026, его слово
     * «пускай будет как у всех, но я должен слышать, что ввёл»):
     * (1) при вводе пароль ВИДЕН по умолчанию — переключатель «Показать пароль»
     *     включён и запоминается, потому что точки незрячему человеку не дают ровно
     *     ничего, а защищают они только от чужих глаз;
     * (2) сохранённый пароль в поле НЕ подставляется: посмотреть его можно только
     *     отдельной кнопкой, и та сперва требует разблокировку телефона — ПИН или
     *     отпечаток ([Unlock]);
     * (3) на это окно запрещён снимок экрана, чтобы пароль не осел в карточках
     *     недавних приложений и не уехал картинкой в чат;
     * (4) пустое поле при сохранении значит «оставить прежний», а не «стереть»:
     *     стирается кнопкой «Забыть сервер».
     */
    private fun webdavEditor() {
        val stored = WebDav.hasPass(act)
        val url = field(
            getString(R.string.webdav_url_title),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        WebDav.url(act)?.let { url.setText(it) }
        val login = field(
            getString(R.string.webdav_user_title),
            InputType.TYPE_CLASS_TEXT,
        )
        WebDav.user(act)?.let { login.setText(it) }
        val pass = field(
            getString(R.string.webdav_pass_title),
            InputType.TYPE_CLASS_TEXT or passInputType(passShown()),
        )
        pass.hint = getString(
            if (stored) R.string.webdav_pass_kept else R.string.webdav_pass_hint
        )
        val show = SwitchCompat(act).apply {
            setText(R.string.webdav_show)
            isChecked = passShown()
            setOnCheckedChangeListener { _, on ->
                setPassShown(on)
                applyPassMode(pass, on)
            }
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(url, lp().apply { bottomMargin = dp(6) })
            addView(login, lp().apply { bottomMargin = dp(6) })
            addView(pass, lp().apply { bottomMargin = dp(6) })
            addView(show)
        }
        val builder = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.webdav_edit_title)
            .setView(box)
            .setPositiveButton(R.string.webdav_save) { _, _ -> saveWebDav(url, login, pass) }
            .setNegativeButton(R.string.toc_close, null)
        if (stored) builder.setNeutralButton(R.string.webdav_reveal, null)
        // Предупреждаем про незащищённый адрес ДО сохранения, а не после: человек
        // вправе вести синхронизацию по локальной сети, но решать должен он.
        val plain = url.text?.toString()?.trim()?.startsWith("http://") == true ||
            WebDav.url(act)?.startsWith("http://") == true
        if (plain) builder.setMessage(getString(R.string.webdav_insecure))
        val dlg = builder.create()
        // Снимок экрана этого окна запрещаем прямо здесь: пароль в поле видим, а
        // миниатюра недавних приложений живёт после закрытия окна.
        dlg.window?.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )
        dlg.show()
        if (stored) {
            // Кнопку вешаем ПОСЛЕ show: штатная кнопка диалога закрывает окно, а
            // проверка разблокировкой — это секунды, и к моменту успеха окна уже не
            // было бы. Поймано живым тестом: пароль «показан», а показать негде.
            dlg.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                revealStored(pass, show)
            }
        }
    }

    /** Помнит ли человек, что хочет видеть пароль (включено по умолчанию). */
    private val passShowKey = "webdav_pass_show"

    private fun passShown(): Boolean = prefs.getBoolean(passShowKey, true)

    private fun setPassShown(on: Boolean) {
        prefs.edit { putBoolean(passShowKey, on) }
    }

    /** Тип поля под режим: секретное или открытое. Разделение вынесено потому, что
     *  режим ставится и при создании поля, и при каждом щелчке переключателя. */
    private fun passInputType(visible: Boolean): Int =
        if (visible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        else InputType.TYPE_TEXT_VARIATION_PASSWORD

    private fun applyPassMode(pass: EditText, visible: Boolean) {
        pass.inputType = InputType.TYPE_CLASS_TEXT or passInputType(visible)
        pass.setSelection(pass.text?.length ?: 0)
    }

    /**
     * Показ сохранённого пароля. Сначала система спрашивает владельца телефона; если
     * на этом телефоне спрашивать нечем (нет ни отпечатка, ни блокировки экрана),
     * говорим об этом словами и всё равно показываем: иначе кнопка была бы обманом,
     * а человек не смог бы узнать свой пароль вовсе.
     */
    private fun revealStored(pass: EditText, show: SwitchCompat) {
        val stored = WebDav.pass(act)
        if (stored.isNullOrEmpty()) {
            toast(getString(R.string.webdav_reveal_none))
            return
        }
        if (!Unlock.can(act)) {
            Diag.log(act, "webdav", "проверка владельца недоступна, показываю пароль без неё")
            putStored(pass, show, stored)
            toast(getString(R.string.webdav_reveal_nolock))
            return
        }
        Unlock.ask(
            act,
            getString(R.string.webdav_reveal),
            onOk = {
                putStored(pass, show, stored)
                // В журнале — только факт показа. Самого пароля здесь ни в каком
                // виде быть не может.
                Diag.log(act, "webdav", "сохранённый пароль показан после проверки")
            },
            onNo = { why ->
                Diag.log(act, "webdav", "показ пароля не состоялся: $why")
                toast(why)
            },
        )
    }

    private fun putStored(pass: EditText, show: SwitchCompat, value: String) {
        // Сначала переключаем режим — он сам делает поле открытым, — потом значение,
        // чтобы диктор прочитал уже читаемое, а не точки.
        if (!show.isChecked) show.isChecked = true else applyPassMode(pass, true)
        pass.setText(value)
        pass.setSelection(value.length)
        // Фокус на поле: диктор сам прочитавшееся значение, и человеку не надо его
        // искать по экрану.
        pass.requestFocus()
    }

    /** Одно поле ввода с подписью, которую диктор скажет и когда поле уже
     *  заполнено: hint при тексте исчезает, поэтому имя ставим и туда, и в
     *  описание доступности.
     *
     *  ЛОВУШКА ПРО ОДНУ СТРОКУ (24.12.2026, поймано на дампе экрана): `isSingleLine
     *  = true` внутри TextView сбрасывает ввод по маске класса и ВЫБИВАЕТ вариант
     *  «пароль» — поле остаётся одинарной строкой, но перестаёт быть секретным:
     *  диктор читает набранный пароль буквами вслух. Проверено дампом: у поля с
     *  `isSingleLine` узел отдаёт `password="false"` и текст целиком. Поэтому одна
     *  строка делаем через `maxLines`, а `inputType` ставим ПОСЛЕ всего. */
    private fun field(label: String, inputType: Int): EditText = EditText(act).apply {
        hint = label
        contentDescription = label
        maxLines = 1
        // Автоподстановку браузера и менеджеров паролей просим не трогать: в этом
        // поле человек набирает адрес своего сервера, а полезная панель поверх
        // поля сбивает обход диктором. Свойство появилось в Android 8 (API 26),
        // поэтому под проверкой версии — на Android 7 его просто нет.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        this.inputType = inputType
    }

    private fun saveWebDav(url: EditText, login: EditText, pass: EditText) {
        val raw = url.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            toast(getString(R.string.webdav_need_url))
            return
        }
        val typed = pass.text?.toString()
        // Пустое поле пароля — «не трогать сохранённый» (см. webdavEditor).
        val keep = if (typed.isNullOrEmpty()) null else typed
        WebDav.save(act, raw, login.text?.toString()?.trim().orEmpty(), keep)
        // Задал сервер — значит синхронизировать хотим туда: место выбираем сразу,
        // иначе человек сохранит адрес и уйдёт, а файл по-прежнему поедет в папку.
        SyncStore.setChosen(act, SyncStore.CLOUD_WEBDAV)
        toast(getString(R.string.webdav_saved))
        refreshRows()
        checkWebDav()
    }

    /** Проверка доступа: достучались ли, подошёл ли вход и можно ли писать.
     *  Папку на сервере заводим здесь же — иначе первый прогон молча упёрся бы
     *  в «нет такой папки», а это ровно то, что человек пришёл проверить. */
    private fun checkWebDav() {
        toast(getString(R.string.webdav_checking))
        val ctx = act.applicationContext
        Thread {
            val err = WebDav.check(ctx)
            // Исход проверки обязан попасть в журнал: человек может позвать её на
            // чужом сервере, где всё держится на присланном diag.log. Пароля тут
            // нет — WebDav.check возвращает только причину словами.
            Diag.log(ctx, "webdav", "проверка доступа: " + (err ?: "сервер отвечает, писать можно"))
            // Догадка (если она есть) обязана быть готова ДО показа окна: кнопка
            // «Подставить адрес» работает по ней, а лезть к серверу ещё раз при
            // нажатии — значит тянуть паузу там, где ответ уже известен.
            val fix = if (err != null) WebDav.davSuggest(ctx) else null
            runOnUiThread {
                if (err == null) {
                    toast(getString(R.string.webdav_check_ok))
                } else if (fix != null) {
                    // Отказ с готовой правкой — окном с кнопкой, а не тостом
                    // (правило msg1942): адрес длинный, человек его переслушивает,
                    // а не переписывает руками.
                    MaterialAlertDialogBuilder(act)
                        .setMessage(getString(R.string.webdav_check_fail, err))
                        .setPositiveButton(R.string.webdav_fix_apply) { _, _ ->
                            if (WebDav.applySuggestion(ctx)) {
                                refreshRows()
                                checkWebDav()
                            } else {
                                // Кэш догадки мог протухнуть за время разговора —
                                // тихо повторять проверку без адреса незачем.
                                toast(getString(R.string.webdav_fix_failed))
                            }
                        }
                        .setNegativeButton(R.string.toc_close, null)
                        .show()
                } else {
                    MaterialAlertDialogBuilder(act)
                        .setMessage(getString(R.string.webdav_check_fail, err))
                        .setPositiveButton(R.string.toc_close, null)
                        .show()
                }
                refreshRows()
            }
        }.start()
    }

    private fun forgetWebDav() {
        WebDav.reset(act)
        toast(getString(R.string.webdav_forgot))
        refreshRows()
    }

    // ---------------- Перенос книг (msg6130) ----------------
    /** Строка «Книги на Диске»: сколько там книг, которых у нас нет. Число берём
     *  из памяти прошлой проверки — лезть в сеть на каждой перерисовке экрана
     *  нельзя. Ещё не считали — так и говорим: «нажми, чтобы проверить». */
    private fun booksLabel(): String {
        val n = SyncStore.diskNew(act)
        return when {
            n < 0 -> getString(R.string.sync_books_check)
            n == 0 -> getString(R.string.sync_books_none)
            else -> getString(R.string.sync_books_get, n)
        }
    }

    /** Включение переноса книг. Сначала считаем объём и спрашиваем: молча вывалить
     *  на Диск сотни мегабайт нельзя. Без входа в Яндекс переносить некуда —
     *  галочку возвращаем назад и говорим почему. */
    private fun onBooksToggle(on: Boolean) {
        if (updatingBooksBox) return
        val request = ++booksPlanRequest
        if (!on) {
            setBooksEnabled(false)
            return
        }
        val trouble = SyncStore.booksTrouble(act)
        if (trouble != null) {
            toast(trouble)
            setBooksEnabled(false)
            return
        }
        val cloud = bookCloud()
        toast(getString(R.string.sync_books_counting))
        Thread {
            val plan = SyncStore.planBooks(act)
            runOnUiThread {
                if (subsection != Subsection.SYNC || request != booksPlanRequest || booksBox?.isChecked != true) {
                    return@runOnUiThread
                }
                if (cloud != bookCloud()) {
                    setBooksEnabled(false)
                    return@runOnUiThread
                }
                val err = plan.error
                when {
                    err != null -> {
                        toast(getString(R.string.sync_books_list_fail, err))
                        setBooksEnabled(false)
                    }
                    plan.up.isEmpty() -> {
                        setBooksEnabled(true)
                        toast(getString(R.string.sync_books_all_there))
                        refreshRows()
                    }
                    else -> askBooksPush(plan, cloud)
                }
            }
        }.start()
    }

    /** Подтверждение заливки: сколько книг и сколько это мегабайт. */
    private fun setBooksEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(SyncStore.KEY_BOOKS, enabled) }
        updatingBooksBox = true
        try {
            booksBox?.isChecked = enabled
        } finally {
            updatingBooksBox = false
        }
    }

    private fun bookCloud(): Pair<String, String> = SyncStore.kind(act) to syncAccountLabel()

    private fun askBooksPush(plan: SyncStore.BookPlan, cloud: Pair<String, String>) {
        val what = getString(R.string.sync_books_what, qty(R.plurals.sync_books_n, plan.up.size), booksSize(plan.upBytes))
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sync_books_title)
            .setMessage(what + "\n\n" + getString(R.string.sync_books_ask))
            .setPositiveButton(R.string.sync_books_go) { _, _ ->
                if (cloud == bookCloud()) {
                    setBooksEnabled(true)
                    startBooksPush(plan)
                } else {
                    setBooksEnabled(false)
                }
            }
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> setBooksEnabled(false) }
            .setOnCancelListener { setBooksEnabled(false) }
            .show()
    }

    private fun startBooksPush(plan: SyncStore.BookPlan) {
        toast(getString(R.string.sync_books_pushing, plan.up.size))
        Thread {
            val res = SyncStore.pushBooks(act, plan)
            runOnUiThread {
                toast(
                    when {
                        res.error != null -> getString(R.string.sync_books_push_fail, res.error)
                        res.failed > 0 -> getString(R.string.sync_books_pushed_part, res.done, res.failed)
                        else -> getString(R.string.sync_books_pushed, res.done)
                    }
                )
                refreshRows()
            }
        }.start()
    }

    /** Забор книг с Диска. Всегда рукой владельца: это десятки мегабайт из
     *  мобильной сети, и решать про них должен он, а не фоновая синхронизация. */
    private fun pullBooksAction() {
        val trouble = SyncStore.booksTrouble(act)
        if (trouble != null) {
            toast(trouble)
            return
        }
        val cloud = bookCloud()
        toast(getString(R.string.sync_books_checking))
        Thread {
            val plan = SyncStore.planBooks(act)
            runOnUiThread {
                if (subsection != Subsection.SYNC || cloud != bookCloud()) return@runOnUiThread
                val err = plan.error
                when {
                    err != null -> toast(getString(R.string.sync_books_list_fail, err))
                    plan.down.isEmpty() -> {
                        toast(getString(R.string.sync_books_none_toast))
                        refreshRows()
                    }
                    else -> askBooksPull(plan, cloud)
                }
            }
        }.start()
    }

    private fun askBooksPull(plan: SyncStore.BookPlan, cloud: Pair<String, String>) {
        val what = getString(R.string.sync_books_what, qty(R.plurals.sync_books_n, plan.down.size), booksSize(plan.downBytes))
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.sync_books_title)
            .setMessage(getString(R.string.sync_books_pull_ask, what))
            .setPositiveButton(R.string.sync_books_pull_go) { _, _ ->
                if (cloud == bookCloud()) startBooksPull(plan)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun startBooksPull(plan: SyncStore.BookPlan) {
        toast(getString(R.string.sync_books_pulling, plan.down.size))
        Thread {
            val (n, err) = SyncStore.pullBooks(act, plan)
            // Забрали — сразу и синхронизация: в файле уже лежат места чтения этих
            // книг, их надо применить (и заодно залить новое, если галочка стоит).
            if (err == null) SyncStore.sync(act)
            val fresh = SyncStore.planBooks(act) // сколько осталось — для строки
            runOnUiThread {
                toast(
                    if (err != null) getString(R.string.sync_books_pull_fail, err)
                    else getString(R.string.sync_books_pulled, n)
                )
                if (fresh.error == null) refreshRows()
            }
        }.start()
    }

    /** Склонённое число книг: «23 книги», «21 книга». */
    private fun qty(resId: Int, n: Int): String = act.qtyPlural(resId, n)

    /** Размер для диалога. Слова те же, что у строки кэша ([sizeText]): «480 МБ» —
     *  одно написание мегабайт на весь экран. Ноль здесь значит «размер узнать
     *  не вышло» (книга из чужой папки может не отдавать столбец размера), и
     *  тогда честнее сказать это словами, чем показать «меньше 1 МБ». */
    private fun booksSize(bytes: Long): String =
        if (bytes <= 0L) getString(R.string.sync_books_size_unknown) else sizeText(bytes)

    /** Смена папки синхронизации. Папка нужна ровно одна на оба устройства, и
     *  её выбор обойти нельзя: Android не даёт писать в чужое облако без
     *  разрешения. Но если папка уже есть (своя, папка книг в облаке или папка
     *  копий) — молчим и пользуемся ею, лишний выбор не навязываем. */
    private fun pickSyncDir() {
        // Касание строки сразу открывает системный выбор папки (30.09.2026, просьба
        // Сержа): окошко с одной строкой «Сменить папку» и кнопкой «Закрыть» вслепую
        // только путало. Если папка уже есть (своя, папка книг в облаке или папка
        // копий) — выбор по-прежнему не навязываем, но и не прячем за окном.
        act.pick(SettingsPicker.SYNC_FOLDER)
    }

    private fun onSyncDirPicked(tree: Uri) {
        if (!persistFolder(tree, write = true)) {
            toast(getString(R.string.settings_folder_grant_error))
            return
        }
        SyncStore.setDir(act, tree)
        // Выбрал папку — значит синхронизация идёт через папку: запоминаем место.
        SyncStore.setChosen(act, SyncStore.CLOUD_FOLDER)
        toast(getString(R.string.sync_dir_saved))
        refreshRows()
    }

    /** Ручной прогон. Работает и при выключенной галочке: галочка отвечает за
     *  фоновую синхронизацию на полке и в читалке, а не за право нажать кнопку. */
    private fun runSyncNow() {
        val trouble = SyncStore.trouble(act)
        if (trouble != null) {
            toast(trouble)
            // Папки нет — сразу предлагаем выбрать: без неё прогон не пойдёт.
            if (SyncStore.kind(act) == SyncStore.CLOUD_FOLDER) pickSyncDir()
            return
        }
        toast(getString(R.string.sync_now))
        Thread {
            SyncStore.sync(act)
            runOnUiThread {
                // Текст отчёта берём из SyncStore — тот же, что ложится в строку
                // «Последняя синхронизация»: одно место, один текст.
                toast(SyncStore.lastResult(act) ?: getString(R.string.sync_same))
                refreshRows()
            }
        }.start()
    }

    /** Ручной путь: унести файл синхронизации самому (msg6086) — «Поделиться»
     *  тем же способом, что и резервная копия. Нужен, когда облака нет вовсе. */
    private fun sendSyncFile() {
        val f = SyncStore.exportFile(act)
        if (f == null) {
            toast(getString(R.string.sync_share_fail))
            return
        }
        try {
            val uri = FileProvider.getUriForFile(act, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, f.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.sync_send)))
        } catch (e: Exception) {
            Diag.log(act, "sync", "ошибка отправки файла синхронизации: ${e.message}")
            toast(getString(R.string.sync_share_fail))
        }
    }

    private fun importSyncFile(uri: Uri) {
        toast(getString(R.string.sync_now))
        val ctx = act.applicationContext
        Thread {
            val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                runOnUiThread { toast(getString(R.string.sync_pick_fail)) }
                return@Thread
            }
            SyncStore.importBytes(ctx, bytes)
            runOnUiThread {
                toast(SyncStore.lastResult(ctx) ?: getString(R.string.sync_same))
                refreshRows()
            }
        }.start()
    }

    /** Что показываем в строке папки: имя и — обязательно — облако это или
     *  память телефона. Папка на телефоне синхронизацией не является, и человек
     *  должен узнать это из строки, а не из тишины. */
    private fun syncDirLabel(): String {
        val tree = SyncStore.folderFor(act) ?: return getString(R.string.sync_dir_none)
        val name = folderLabel(tree).ifBlank { tree.lastPathSegment ?: "" }
        return name + ", " + getString(
            if (SyncStore.isCloud(tree)) R.string.sync_dir_cloud else R.string.sync_dir_local
        )
    }

    /** Проверка, что в выбранную папку реально можно писать автоматически
     *  (0.3.43, msg1075/1077). Некоторые сторонние проводники (MixPlorer)
     *  отдают tree-uri, но не умеют createDocument — автобэкап тогда молча не
     *  работает, а раньше ещё и ронял приложение. Проверяем сразу созданием и
     *  удалением пробника и предупреждаем, если папка не подходит. */
    private fun probeBackupDir(tree: Uri) {
        val ctx = act.applicationContext
        Thread {
            val saf = BackupStore.probeFolder(ctx, tree)
            val realDir = if (saf) null else AllFiles.resolveDir(ctx, tree)
            val canUseReal = realDir != null && AllFiles.granted(ctx)
            val writable = saf || (canUseReal && AllFiles.probeViaRealPath(ctx, tree))
            runOnUiThread {
                if (subsection != Subsection.BACKUP || BackupStore.dirUri(ctx) != tree) return@runOnUiThread
                when {
                    writable -> toast(getString(R.string.backup_dir_saved))
                    realDir != null && !canUseReal -> AllFiles.ask(act, getString(R.string.all_files_explain))
                    else -> toast(getString(R.string.backup_dir_unwritable))
                }
            }
        }.start()
    }

    /** Системный провайдер может читать копию из облака. */
    private fun onBackupFilePicked(uri: Uri) {
        val ctx = act.applicationContext
        Thread {
            val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            val info = bytes?.takeIf { it.isNotEmpty() }?.let { BackupStore.parse(ctx, it) }
            runOnUiThread {
                if (subsection != Subsection.BACKUP) return@runOnUiThread
                when {
                    bytes == null || bytes.isEmpty() -> toast(getString(R.string.backup_restore_fail, "файл не читается"))
                    info == null || (!info.hasSettings && !info.hasBooks) -> toast(getString(R.string.backup_bad_file))
                    else -> confirmRestore(bytes, info)
                }
            }
        }.start()
    }

    private fun confirmRestore(bytes: ByteArray, info: BackupStore.BackupFile) {
        // 30.09.2026: галочек «что брать» больше нет — восстанавливаем всё, что
        // есть в файле. Окно остаётся подтверждением: по нему слышно, копия от
        // какого числа и что в ней лежит.
        val msg = StringBuilder(
            getString(R.string.backup_preview_title, backupDateStr(info.createdAt))
        )
        if (info.hasSettings) msg.append("\n").append(getString(R.string.backup_block_settings))
        if (info.hasBooks) {
            msg.append("\n").append(
                getString(R.string.backup_line_books, info.bookCount, info.bookmarkCount, info.quoteCount)
            )
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.backup_blocks_restore)
            .setMessage(msg)
            .setPositiveButton(R.string.backup_restore_go) { _, _ ->
                val ctx = act.applicationContext
                Thread {
                    val res = BackupStore.restore(ctx, bytes, info.hasSettings, info.hasBooks)
                    runOnUiThread {
                        if (res == null) {
                            toast(getString(R.string.backup_restore_fail, "файл повреждён"))
                        } else {
                            toast(getString(
                                R.string.backup_restore_result,
                                res.booksAdded, res.booksUpdated, res.quotesAdded,
                            ))
                        }
                        refreshRows()
                    }
                }.start()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun backupDateStr(ts: Long): String {
        val fmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault())
        return fmt.format(java.util.Date(ts))
    }

    private fun pickBackupAuto() {
        val values = arrayOf(
            BackupStore.AUTO_OFF, "day", BackupStore.AUTO_DEFAULT, "month",
        )
        val cur = values.indexOf(
            prefs.getString(BackupStore.KEY_AUTO, BackupStore.AUTO_DEFAULT)
        ).takeIf { it >= 0 } ?: values.indexOf(BackupStore.AUTO_DEFAULT)
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.backup_auto_dialog)
            .setSingleChoiceItems(
                arrayOf(
                    getString(R.string.backup_auto_off),
                    getString(R.string.backup_auto_day),
                    getString(R.string.backup_auto_week),
                    getString(R.string.backup_auto_month),
                ),
                cur,
            ) { d, which ->
                prefs.edit { putString(BackupStore.KEY_AUTO, values[which]) }
                d.dismiss()
                refreshRows()
            }
            .setNegativeButton(R.string.toc_close, null)
            .show()
    }

    private fun backupAutoLabel(): String = getString(
        when (prefs.getString(BackupStore.KEY_AUTO, BackupStore.AUTO_DEFAULT)
            ?: BackupStore.AUTO_DEFAULT) {
            BackupStore.AUTO_OFF -> R.string.backup_auto_off
            "day" -> R.string.backup_auto_day
            "month" -> R.string.backup_auto_month
            else -> R.string.backup_auto_week
        }
    )

    /** Расписание копий выключено (или не выбиралось). */
    private fun backupAutoOff(): Boolean =
        (prefs.getString(BackupStore.KEY_AUTO, BackupStore.AUTO_DEFAULT)
            ?: BackupStore.AUTO_DEFAULT) == BackupStore.AUTO_OFF

    /** Строка расписания с датой последней копии (0.4.86, msg7020): раньше даты
     *  в списке не было вовсе, и по строке нельзя было понять, работает ли
     *  расписание. Информация добавляется, остановка — нет. */
    private fun backupAutoText(): CharSequence {
        val base = valueLine(getString(R.string.backup_auto_title), backupAutoLabel())
        if (backupAutoOff()) return base
        val last = BackupStore.lastBackupAt(act)
        if (last <= 0L) return base
        return SpannableStringBuilder(base).append(", ")
            .append(getString(R.string.backup_auto_last, backupDateStr(last)))
    }

    // ---------------- Диагностика обновлений ----------------
    // Выбор «Автоматически / Вручную» убран: автопроверка теперь флажок в
    // «Разном» (UpdateFlow.KEY_AUTO), ручная — кнопка «Проверить обновление».

    private fun startIndex(): Int =
        if (prefs.getString(MainActivity.KEY_START, MainActivity.START_LAST) == MainActivity.START_LAST) 1 else 0

    /** Значение ползунка скорости/тона для подписи и озвучки («0.8», «1.2»). */
    private fun rateLabel(rate: Float): String = RateSteps.label(rate)

    // ---------------- Папка с книгами ----------------

    private fun treeUri(): String? = prefs.getString(LibraryActivity.KEY_TREE, null)

    private fun onFolderPicked(tree: Uri) {
        val writable = persistFolder(tree, write = true)
        if (!writable && !persistFolder(tree, write = false)) {
            toast(getString(R.string.settings_folder_grant_error))
            return
        }
        prefs.edit { putString(LibraryActivity.KEY_TREE, tree.toString()) }
        val hint = if (writable) R.string.folder_hint else R.string.settings_folder_read_only
        toast(getString(R.string.folder_saved) + ". " + getString(hint))
        refreshRows()
    }

    private fun persistFolder(tree: Uri, write: Boolean): Boolean {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val flags = if (write) read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION else read
        return runCatching { contentResolver.takePersistableUriPermission(tree, flags) }.isSuccess
    }

    /** Человеческое имя папки из tree-uri (например "primary:Books" -> "Books"). */
    private fun folderLabel(tree: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return ""
        val raw = if (docId.contains(':')) docId.substringAfter(':') else docId
        return raw.substringAfterLast('/').ifBlank { raw }
    }

    // ---------------- Формат скачивания из каталога ----------------
    // Отдельной «папки скачивания» больше нет (20.11.2026, объединение папок
    // по предложению Сержа): каталог качает в папку книг, её выбирает строка
    // «Папка книг» выше. Старый ключ OpdsPrefs.KEY_DL_DIR игнорируется, метлу
    // старого значения делает DownloadStore при первой записи.

    private fun dlFormatKey(): String {
        val key = prefs.getString(OpdsPrefs.KEY_DL_FMT, OpdsPrefs.DEFAULT_DL_FMT)
            ?: OpdsPrefs.DEFAULT_DL_FMT
        return OPDS_READABLE_FORMATS.firstOrNull { it.first == key }?.first
            ?: OpdsPrefs.DEFAULT_DL_FMT
    }

    private fun dlFormatIndex(): Int =
        OPDS_READABLE_FORMATS.indexOfFirst { it.first == dlFormatKey() }.coerceAtLeast(0)

    // ---------------- Плеер для списков голоса ----------------

    /** #70: выбор движка, языка и голоса работает и без открытой книги. У живой
     *  книги это её плеер (выбор слышен сразу), без книги на время списка
     *  поднимаем временный движок и гасим его, когда список закрыли: выбор всё
     *  равно уходит в настройки и подхватится при следующем открытии книги
     *  (MainActivity читает KEY_ENGINE / KEY_VOICE / KEY_VOICE_LANG). Раньше на
     *  это место был тост «сначала открой книгу» — Сергей упёрся в него в 0.3.40
     *  (msg766). [onReady] получает плеер и признак «временный»: временный надо
     *  погасить самому, когда диалог закрылся.
     *
     *  #75 (msg5618): это же и `VoicePicker.Host.withPlayer` — списки движка,
     *  языка и голоса открывает общий набор. */
    private fun settingsPlayer(): SpeechPlayer? = MainActivity.active?.player?.takeIf {
        it.isReady && it.enginePackage == prefs.getString(MainActivity.KEY_ENGINE, null)
    }

    private fun withVoiceEngine(titleRes: Int, onReady: (SpeechPlayer, Boolean) -> Unit) {
        val live = settingsPlayer()
        if (live != null) {
            onReady(live, false)
            return
        }
        val engine = prefs.getString(MainActivity.KEY_ENGINE, null)
        val tmp = SpeechPlayer(act.applicationContext)
        val loading = MaterialAlertDialogBuilder(act)
            .setTitle(titleRes)
            .setMessage(R.string.engine_loading)
            .setNegativeButton(R.string.toc_close, null)
            .show()
        tmp.setEngine(engine) { ok ->
            if (act.isFinishing || act.isDestroyed || !loading.isShowing) {
                tmp.shutdown()
                return@setEngine
            }
            if (!ok) {
                // 0.4.82: движок поднялся с ответом «успех», но его уже погасили,
                // — это тоже считаем отказом; выбор при этом НЕ трогаем.
                //
                // 17.11.2026, журнал тестера 18:14:39 (она просто открыла
                // «Настройки чтения», а её `dev.msvoice.tts` в этот момент
                // не поднялся): отсюда уходила строка `KEY_ENGINE` — и читалка
                // навсегда оставалась говорить системным голосом. Отказ на одном
                // запуске — не повод стирать выбор человека: закрываем окно,
                // при следующем открытии книги движок пробуем снова.
                Diag.log(
                    act, "tts",
                    "выбранный движок ${prefs.getString(MainActivity.KEY_ENGINE, null) ?: "системный"} " +
                        "не запустился — читаю системным, выбор оставляю в силе"
                )
                runCatching { loading.dismiss() }
                tmp.shutdown()
                toast("Не удалось запустить голосовой движок")
                return@setEngine
            }
            runCatching { loading.dismiss() }
            onReady(tmp, true)
        }
    }


    // ---------------- Диагностика ----------------

    private fun sendDiagLog() {
        Diag.log(act, "app", "=== ПОЛЬЗОВАТЕЛЬ НАЖАЛ «ОТПРАВИТЬ ЛОГ» (из настроек) ===")
        try {
            val f = Diag.fileUri(act)
            if (!f.exists() || f.length() == 0L) {
                toast("Лог пока пуст — сначала повтори сценарий")
                return
            }
            val uri = FileProvider.getUriForFile(act, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "BookVoice diag.log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.log_sent_hint)))
        } catch (e: Exception) {
            Diag.log(act, "app", "ошибка отправки лога: ${e.message}")
            toast("Не удалось отправить лог: ${e.message}")
        }
    }

    private fun dp(v: Float): Int = (v * act.resources.displayMetrics.density).toInt()
    private fun dp(v: Int): Int = dp(v.toFloat())

    private fun toast(msg: String) = Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
}
