package com.cuber.bookvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ПРОВЕРКА АДРЕСА СЕРВЕРА (24.12.2026, вместе с WebDAV).
 *
 * Что тут проверяется и почему именно это: человек вставляет в поле то, что ему
 * дал админ его NextCloud, — с косой чертой на конце, без протокола, с пробелами
 * вокруг. Ошибка в этом разборе стоит дороже, чем кажется: молча ушедший на http
 * вместо https пароль или обрезанный на решётке путь выглядят как «сервер не
 * отвечает», и человек час ищет причину не там.
 *
 * `rebase` — разбор перенаправления: NextCloud на устаревший путь
 * `/remote.php/webdav/…` отвечает не ошибкой, а «иди сюда», и если мы не умеем
 * пойти, человек видит 301 вместо своей папки.
 *
 * Остальное (само хозяйство HTTP, ответ PROPFIND) в JVM-тесте недоступно: там
 * нужны живой сервер и Android. Это проверено на эмуляторе против реального
 * сервера — см. AGENTS.md, секция про WebDAV.
 */
class WebDavTest {

    @Test
    fun `адрес приводится к рабочему виду`() {
        // Пусто и пробелы — не адрес.
        assertEquals("", WebDav.normalize(""))
        assertEquals("", WebDav.normalize("   "))
        // Косая черта на конце рождает пустой сегмент пути: убираем.
        assertEquals("https://cloud.site/dav/BookVoice", WebDav.normalize("https://cloud.site/dav/BookVoice/"))
        // Пробелы вокруг вставленного из письма — частое дело.
        assertEquals("https://cloud.site/dav", WebDav.normalize("  https://cloud.site/dav  "))
        // Протокол не написан — домысливаем https, а не http: «забыл s» не должно
        // уводить пароль в открытый текст.
        assertEquals("https://cloud.site/dav", WebDav.normalize("cloud.site/dav"))
        // Явный http уважаем: локальная сеть без сертификата — норма.
        assertEquals("http://192.168.1.20:8080/dav", WebDav.normalize("http://192.168.1.20:8080/dav"))
        // Порт, путь с точкой и дефисом, кириллица в имени папки — всё остаётся.
        assertEquals(
            "https://сервер.домен:8443/remote.php/dav/files/serge/BookVoice",
            WebDav.normalize("https://сервер.домен:8443/remote.php/dav/files/serge/BookVoice"),
        )
    }

    @Test
    fun `имя книги становится адресом без потерь`() {
        // Пробел, кириллица, точка и расширение: всё уходит в проценты, кроме
        // букв, цифр и четырёх знаков, которые стандарт считает безопасными.
        assertEquals(
            "%D0%9A%D0%BD%D0%B8%D0%B3%D0%B0%20%D0%BE%D0%B4%D0%BD%D0%B0.txt",
            WebDav.escape("Книга одна.txt"),
        )
        // Тире-среднее (em dash) — его любит DownloadStore в именах «автор —
        // название»: три байта UTF-8, и ни одного из них нельзя оставить как есть.
        assertEquals(
            "%D0%A2%D0%BE%D0%BB%D1%81%D1%82%D0%BE%D0%B9%20%E2%80%94%20" +
                "%D0%90%D0%BD%D0%BD%D0%B0%20Karenina.txt",
            WebDav.escape("Толстой — Анна Karenina.txt"),
        )
        // Решётка в середине имени обрезала бы путь на середине (это якорь
        // адреса), «?» уводила бы в запрос, «&» ломала бы имена на Apache.
        assertEquals("a%23b%3Fc%26d", WebDav.escape("a#b?c&d"))

        // Путь: косые черты разделяют, а не кодируются; пустые сегменты и точки
        // из «a//./b» сервер превратил бы в лишние папки.
        assertEquals("books/%D0%9A%D0%BD%D0%B8%D0%B3%D0%B0%20%231.txt", WebDav.encoded("books/Книга #1.txt"))
        assertEquals("a/b", WebDav.encoded("a//./b/"))
        assertEquals("", WebDav.encoded(""))
    }

    @Test
    fun `перенаправление ведёт нас за собой`() {
        // NextCloud: просили файл внутри нашей папки, сервер переставил на
        // канонический путь — снимаем хвост и запоминаем новую папку.
        val from = "https://cloud.site/remote.php/webdav/BookVoice"
        val to = WebDav.rebase(
            from,
            "https://cloud.site/remote.php/dav/files/serge/BookVoice/books/Книга%20одна.txt",
            "books/Книга одна.txt",
        )
        assertEquals("https://cloud.site/remote.php/dav/files/serge/BookVoice", to)

        // Относительный Location (только путь) — достраиваем от текущего адреса.
        val rel = WebDav.rebase(from, "/remote.php/dav/files/serge/BookVoice/books/x.txt", "books/x.txt")
        assertEquals("https://cloud.site/remote.php/dav/files/serge/BookVoice", rel)

        // Запрос самой папки: хвоста нет, адрес и есть ответ.
        val root = WebDav.rebase(from, "https://cloud.site/nextcloud/BookVoice/", "")
        assertEquals("https://cloud.site/nextcloud/BookVoice", root)

        // Мусор вместо адреса — отказ, а не выдуманный адрес: зациклить нас
        // перенаправление не должно, вызывающий считает прытки.
        assertNull(WebDav.rebase("не-адрес", "https://cloud.site/x", ""))
    }
}
