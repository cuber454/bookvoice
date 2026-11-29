package com.cuber.bookvoice

import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.io.Writer

/** Вызывающий сериализует запись одного файла. Старые данные доступны до замены. */
internal fun File.writeAtomically(write: (Writer) -> Unit) {
    val pending = File(parentFile, "$name.new")
    try {
        FileOutputStream(pending).use { stream ->
            val writer = stream.bufferedWriter(Charsets.UTF_8)
            write(writer)
            writer.flush()
            stream.fd.sync()
        }
        Os.rename(pending.path, path)
    } finally {
        pending.delete()
    }
}
