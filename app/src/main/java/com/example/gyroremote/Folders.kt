package com.example.gyroremote

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Збережений файл, хоч би в якій папці він лежав. */
abstract class Saved(val folder: Folder, val name: String, val time: Long) {
    abstract fun read(): InputStream
    abstract fun delete(): Boolean
    abstract fun rename(to: String): Boolean
}

/** Папка для файлів: звичайна або та, яку вибрали у вікні Android. */
interface Folder {
    /** Як назвати її людині. */
    val title: String

    /** Чи можна нею зараз користуватись. */
    fun alive(): Boolean
    fun list(): List<Saved>

    /** Пише файл, старий з тією самою назвою заміняє. */
    fun write(name: String, fill: (OutputStream) -> Unit): Saved
    fun find(name: String): Saved? = list().firstOrNull { it.name == name }
}

class DiskFolder(private val dir: File, override val title: String) : Folder {
    private inner class Item(private val f: File) : Saved(this, f.name, f.lastModified()) {
        override fun read(): InputStream = f.inputStream()
        override fun delete() = f.delete()
        override fun rename(to: String) = f.renameTo(File(f.parentFile, to))
    }

    override fun alive() = dir.isDirectory || dir.mkdirs()
    override fun list(): List<Saved> = dir.listFiles { f -> f.isFile }?.map { Item(it) } ?: emptyList()
    override fun find(name: String): Saved? = File(dir, name).takeIf { it.isFile }?.let { Item(it) }

    override fun write(name: String, fill: (OutputStream) -> Unit): Saved {
        if (!alive()) throw IOException("нема доступу до папки")
        val f = File(dir, name)
        f.outputStream().use(fill)
        return Item(f)
    }
}

/** Папка, яку людина вибрала сама. Android дає до неї доступ лише через свої документи. */
class TreeFolder(context: Context, private val tree: Uri) : Folder {
    private val files = context.contentResolver
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    override val title: String
        get() {
            val id = DocumentsContract.getTreeDocumentId(tree)
            val path = id.substringAfter(':', id).ifEmpty { "корінь" }
            return if (id.startsWith("primary:")) path else if (id.contains(':')) "SD-карта/$path" else path
        }

    private inner class Item(private val uri: Uri, name: String, time: Long) : Saved(this, name, time) {
        override fun read(): InputStream = files.openInputStream(uri) ?: throw FileNotFoundException(name)
        override fun delete() = attempt { DocumentsContract.deleteDocument(files, uri) } ?: false
        override fun rename(to: String) = attempt { DocumentsContract.renameDocument(files, uri, to) != null } ?: false
    }

    /** Папку могли видалити, картку вийняти, а доступ забрати: усе це - просто «не вийшло». */
    private fun <T> attempt(action: () -> T): T? = try {
        action()
    } catch (_: Exception) {
        null
    }

    override fun alive() = attempt {
        files.query(root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() }
    } ?: false

    override fun list(): List<Saved> = attempt {
        val out = ArrayList<Saved>()
        val inside = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        files.query(inside, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(3) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                out += Item(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), c.getString(1) ?: continue, c.getLong(2))
            }
        }
        out
    } ?: emptyList()

    override fun write(name: String, fill: (OutputStream) -> Unit): Saved {
        try {
            val old = query(name)
            // загальний тип: інакше Android сам дописав би до назви ще одне розширення
            val uri = old ?: DocumentsContract.createDocument(files, root, if (name.endsWith(".jpg")) "image/jpeg" else "application/octet-stream", name)
                ?: throw IOException("папка не приймає файлів")
            (files.openOutputStream(uri, "wt") ?: throw IOException("файл не відкривається")).use(fill)
            return Item(uri, name, System.currentTimeMillis())
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {                             // доступ забрано, папки нема
            throw IOException(e.message ?: "папка недоступна")
        }
    }

    private fun query(name: String): Uri? {
        val inside = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        files.query(inside, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        return null
    }
}
