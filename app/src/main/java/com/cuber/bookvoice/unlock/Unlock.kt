package com.cuber.bookvoice.unlock

import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.cuber.bookvoice.R

/**
 * Проверка «это правда владелец телефона» перед показом сохранённого секрета.
 *
 * ЗАЧЕМ ОТДЕЛЬНЫЙ ПАКЕТ. У проекта правило: компиляция обязана проходить без строк
 * `w: … is deprecated`, потому что «почистить по подсказке IDE» уже ломало обход
 * текста диктором, а глобальное подавление слепит глаза остальному коду. Здесь
 * подавление нужно ровно на одном вызове: единственный способ попросить у Android
 * подтверждение ПИНа или паролем на версиях 28 и 29 — это устаревший
 * `setDeviceCredentialAllowed(true)`. Он помечен устаревшим не потому, что сломан: в
 * Android 11 (API 30) появилось современное `setAllowedAuthenticators`, которое умеет
 * то же самое. На 30+ мы идём новым путём, ниже — прежним, потому что другого нет.
 * Подавление живёт в этом файле и объяснено здесь, а не размазано по сборке.
 * ПРАВИЛО ПЕРЕПРОСМОТРА: убрать ветку ниже 30 и подавление, когда minSdk дорастёт
 * до 30.
 *
 * КУДА ЭТО ИДЁТ. Биометрия сама по себе нас интересует меньше, чем ПИН: у незрячего
 * человека сканер пальца работает хуже разблокировки нажатием, палец ищут глазами.
 * Поэтому на 30+ просим «отпечаток ИЛИ ПИН/пароль».
 *
 * ЧЕГО ЗДЕСЬ НЕТ СОЗНАТЕЛЬНО. Отрицательной кнопки («Отмена»): система отказывается
 * показывать окно проверки с кнопкой отмены, когда разрешена разблокировка паролем,
 * и исключение пришло бы прямо в руки человеку. Отменяется свайпом или кнопкой
 * «Назад» — это даёт сама система, и у неё же есть подсказка.
 */
object Unlock {

    /** Можно ли на этом телефоне требовать разблокировку вовсе. */
    fun can(c: Context): Boolean = runCatching {
        BiometricManager.from(c).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    /** Способ, который мы готовы принять: на Android 11 и новее — отпечаток или ПИН,
     *  на прежних только биометрия, там канал для ПИна неистребимо устарел. */
    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_STRONG

    /**
     * Попросить у системы подтвердить владельца. [onOk] вызывается на главной нитке
     * только при успехе, [onNo] — при отказе, отмене или недоступности, с текстом для
     * человека. Никаких секретов наружу не отдаём: только да, нет и причину.
     */
    fun ask(act: FragmentActivity, title: String, onOk: () -> Unit, onNo: (String) -> Unit) {
        val prompt = BiometricPrompt(
            act,
            ContextCompat.getMainExecutor(act),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()

                // onAuthenticationFailed НЕ переопределяем: это «одна попытка не
                // прошла», система держит окно и даёт ещё, а наша фраза поверх него
                // только сбила бы человека.

                override fun onAuthenticationError(code: Int, message: CharSequence) =
                    onNo(why(act, code, message))
            },
        )
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(authenticators())
        if (Build.VERSION.SDK_INT < 30) {
            // Единственный способ пустить человека с ПИном на Android 7-10 (см. шапку).
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        runCatching { prompt.authenticate(builder.build()) }
            .onFailure { onNo(act.getString(R.string.unlock_unavailable, it.message ?: "")) }
    }

    /** Причина отказа словами, а не числом: журнал читает человек, и он же должен
     *  понять, что делать дальше. Системный текст подсказки остаётся, если он есть
     *  и точнее нашей формулировки (у разных оболочек он разный). */
    private fun why(c: Context, code: Int, message: CharSequence): String {
        val m = message.toString().trim()
        return when (code) {
            BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_CANCELED,
            BiometricPrompt.ERROR_NEGATIVE_BUTTON -> c.getString(R.string.unlock_canceled)
            BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> c.getString(R.string.unlock_no_lock)
            BiometricPrompt.ERROR_NO_BIOMETRICS, BiometricPrompt.ERROR_HW_NOT_PRESENT,
            BiometricPrompt.ERROR_HW_UNAVAILABLE -> m.ifBlank { c.getString(R.string.unlock_no_biometric) }
            BiometricPrompt.ERROR_TIMEOUT -> c.getString(R.string.unlock_timeout)
            BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT ->
                c.getString(R.string.unlock_lockout)
            else -> m.ifBlank { c.getString(R.string.unlock_failed_code, code) }
        }
    }
}
