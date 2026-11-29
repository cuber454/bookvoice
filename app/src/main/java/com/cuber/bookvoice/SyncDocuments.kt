package com.cuber.bookvoice

/** Файлы прогресса одного облачного аккаунта. */
internal interface SyncDocuments {
    fun list(): List<SyncDocument>
    fun read(document: SyncDocument): String
    fun write(name: String, existing: SyncDocument?, text: String)
}

internal data class SyncDocument(val name: String, val id: String)

internal class SyncDocumentException(message: String) : Exception(message)

internal const val SYNC_DOCUMENT_PREFIX = "BookVoice_sync"
private val deviceDocumentName = Regex("${SYNC_DOCUMENT_PREFIX}_[0-9a-f]{32}\\.json")

internal fun isSyncDocument(name: String): Boolean =
    name == SyncStore.FILE_NAME || deviceDocumentName.matches(name)
