package com.cuber.bookvoice

import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.Writer

/**
 * Запись файла «через временный» (06.12.2026, взято из правки участника).
 *
 * Зачем. Индекс разобранных книг и настройки читалки перезаписываются целиком:
 * файл стирается и пишется заново. Обрыв в этот момент (питание, смерть
 * процесса, отключение диска) оставлял недописанный файл — и читалка теряла
 * ВЕСЬ кэш разбора или настройки, а не одну запись.
 *
 * Здесь данные сначала пишутся в соседний `имя.new`, сбрасываются на диск
 * (`fd.sync`), и только потом переименовываются. Переименование в пределах одной
 * папки атомарно: снаружи виден либо прежний файл, либо новый, но не половина.
 *
 * Вызывающий сам отвечает за то, чтобы один и тот же файл не писали двое
 * одновременно: временное имя у них было бы общим.
 */
internal fun File.writeAtomically(write: (Writer) -> Unit) {
    val dir = parentFile ?: throw IllegalArgumentException("writeAtomically: у файла нет папки — $path")
    if (!dir.isDirectory) dir.mkdirs()
    val pending = File(dir, "$name.new")
    try {
        FileOutputStream(pending).use { stream ->
            val writer = stream.bufferedWriter(Charsets.UTF_8)
            write(writer)
            writer.flush()
            // Без fsync переименование могло обогнать данные: файл на месте, а
            // байты ещё в кэше, и после обрыва он оказался бы пустым.
            stream.fd.sync()
        }
        Os.rename(pending.path, path)
    } finally {
        pending.delete()
    }
}
