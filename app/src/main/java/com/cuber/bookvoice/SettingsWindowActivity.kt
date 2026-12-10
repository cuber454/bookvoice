package com.cuber.bookvoice

import android.Manifest
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts

internal enum class SettingsPicker {
    BOOK_FOLDER, SCAN_FOLDER, BACKUP_FOLDER, SYNC_FOLDER, BACKUP_FILE, SYNC_FILE,
}

/** Окно «Настройки» (редизайн msg1676+): открывается ПОВЕРХ полки из меню «⋮»
 *  Библиотеки, как книга (и поверх читалки из её «⋮» — читалка закрывается,
 *  место книги сохранено, как было в модели вкладок). Вернуться = закрыть окно.
 *
 *  Страница настроек строится при каждом открытии окна: вход всегда начинается
 *  с корневого меню разделов (открытый в прошлый раз раздел не держим). Единственное
 *  исключение — пересоздание того же окна (msg5730: смена размера текста): там
 *  раздел возвращается, иначе человек после выбора оказывался бы в корне.
 */
class SettingsWindowActivity : SectionActivity() {

    private val settings = SettingsActivity(this)

    private var restoreState: Bundle? = null
    private var pendingPicker: SettingsPicker? = null
    private var pendingCallRewind: String? = null

    private val treePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::acceptSelection)
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::acceptSelection)
    private val callPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val rewind = pendingCallRewind
        pendingCallRewind = null
        if (rewind != null) settings.onCallPermissionResult(granted, rewind)
    }

    private fun acceptSelection(uri: Uri?) {
        val picker = pendingPicker
        pendingPicker = null
        if (picker != null && uri != null) settings.onPickerResult(picker, uri)
    }

    internal fun pick(action: SettingsPicker) {
        if (pendingPicker != null) return
        LibraryActivity.suppressNextAutoOpen = true
        pendingPicker = action
        try {
            when (action) {
                SettingsPicker.BACKUP_FILE -> filePicker.launch(arrayOf("*/*"))
                SettingsPicker.SYNC_FILE -> filePicker.launch(arrayOf("application/json", "text/plain", "*/*"))
                else -> treePicker.launch(null)
            }
        } catch (_: android.content.ActivityNotFoundException) {
            pendingPicker = null
            Toast.makeText(this, R.string.settings_picker_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    internal fun requestCallPermission(rewind: String) {
        if (pendingCallRewind != null) return
        pendingCallRewind = rewind
        callPermission.launch(Manifest.permission.READ_PHONE_STATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Результат пикера может прийти уже в новый экземпляр окна.
        restoreState = savedInstanceState
        pendingPicker = SettingsPicker.entries.firstOrNull { it.name == savedInstanceState?.getString(KEY_PICKER) }
        pendingCallRewind = savedInstanceState?.getString(KEY_CALL_REWIND)
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        settings.saveNavigation(outState)
        outState.putString(KEY_PICKER, pendingPicker?.name)
        outState.putString(KEY_CALL_REWIND, pendingCallRewind)
    }

    override fun buildSection(intent: android.content.Intent?) {
        // msg1756: имя окна = «Настройки», а не label приложения. При появлении окно
        // объявляет свой window title; перенос фокуса на заголовок Jieshuo на свежем
        // окне роняет — имя должно жить в самом окне (тот же фикс, что полке 0.3.80).
        setTitle(getString(R.string.settings_title))
        settings.build(container)
        // Пересоздание после смены размера текста: вернуть тот же раздел, иначе
        // человек окажется в корне и не поймёт, применилось ли вообще.
        restoreState?.let(settings::restoreNavigation)
        restoreState = null
    }

    override fun resumeSection(arrival: Boolean) {
        // Первый показ окна — свежий вход: фокус на заголовок окна (msg1666).
        // Возвраты из пикеров флаг не получают — фокус не трогаем (msg1465).
        settings.resume()
    }

    override fun onSectionBackKey(): Boolean = settings.onBackKey()

    /** Уход на полку-дом — «назад» в корне настроек либо «⋮ → Библиотека». Окно
     *  закрывается, и полка внизу не должна прыгать в последнюю книгу (msg1695,
     *  тот же класс, что у Каталога). Флаг гасим ЗДЕСЬ, до finish(): подавление
     *  в onDestroy полагается на порядок жизненного цикла, а он не гарантирован —
     *  onResume полки может случиться раньше onDestroy окна. */
    override fun rootBack() {
        LibraryActivity.suppressNextAutoOpen = true
        Diag.log(this, "nav", "окно Настроек уходит на полку — авто-открытие погашено")
        super.rootBack()
    }

    override fun onDestroy() {
        super.onDestroy()
        // msg5640: плеер образца фразы («Прослушать» без книги) гасим на выходе
        // из Настроек. Временный движок для списков гасит сам набор (VoicePicker),
        // когда список закрыт, — за него тут не отвечаем.
        settings.shutdownSample()
    }

    companion object {
        private const val KEY_PICKER = "settings_picker"
        private const val KEY_CALL_REWIND = "settings_call_rewind"
    }
}
