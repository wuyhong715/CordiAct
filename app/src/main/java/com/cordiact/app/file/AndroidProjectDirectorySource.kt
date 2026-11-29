package com.cordiact.app.file

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.cordiact.core.development.ProjectDirectoryEntry
import com.cordiact.core.development.ProjectDirectorySource
import java.io.IOException
import java.io.InputStream

/** Reads a system-selected directory with the temporary tree grant. Call from an I/O dispatcher. */
internal class AndroidProjectDirectorySource(
    private val resolver: ContentResolver,
    private val tree: Uri,
) : ProjectDirectorySource {
    init {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && !tree.authority.isNullOrBlank() &&
            tree.query == null && tree.fragment == null && tree.pathSegments.size == 2 &&
            DocumentsContract.isTreeUri(tree)) { "请选择系统文件选择器中的项目目录" }
    }

    override val rootId: String = DocumentsContract.getTreeDocumentId(tree).also {
        require(it.isNotBlank()) { "项目目录标识无效" }
    }

    override val rootName: String
        get() {
            var name: String? = null
            readEntries(DocumentsContract.buildDocumentUriUsingTree(tree, rootId)) { entry ->
                if (name != null || entry.id != rootId || !entry.directory) {
                    throw IOException("文件提供方返回了无效的项目目录")
                }
                name = entry.name
            }
            return name ?: throw IOException("无法读取所选目录的名称")
        }

    override fun forEachChild(directoryId: String, visit: (ProjectDirectoryEntry) -> Unit) =
        readEntries(DocumentsContract.buildChildDocumentsUriUsingTree(tree, directoryId), visit)

    private fun readEntries(uri: Uri, visit: (ProjectDirectoryEntry) -> Unit) {
        checkInterrupted()
        val cursor = resolver.query(uri, PROJECTION, null, null, null)
            ?: throw IOException("无法读取所选目录")
        cursor.use {
            checkInterrupted()
            val extras = cursor.extras
            if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
                throw IOException("文件提供方未返回完整的目录内容，请稍后重试")
            }
            val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val typeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val flagsColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_FLAGS)
            while (cursor.moveToNext()) {
                checkInterrupted()
                val id = cursor.requiredText(idColumn)
                val name = cursor.requiredText(nameColumn, allowWhitespace = true)
                val mimeType = cursor.requiredText(typeColumn)
                if (cursor.getType(flagsColumn) != Cursor.FIELD_TYPE_INTEGER) {
                    throw IOException("文件提供方返回了无效的目录条目")
                }
                if (cursor.getInt(flagsColumn) and Document.FLAG_VIRTUAL_DOCUMENT != 0) {
                    throw IOException("所选目录包含无法直接读取的虚拟文件")
                }
                visit(ProjectDirectoryEntry(id = id, name = name, directory = mimeType == Document.MIME_TYPE_DIR))
                checkInterrupted()
            }
            checkInterrupted()
        }
    }

    override fun openFile(id: String): InputStream {
        checkInterrupted()
        val file = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        return resolver.openInputStream(file) ?: throw IOException("无法打开所选目录中的文件")
    }

    private fun Cursor.requiredText(column: Int, allowWhitespace: Boolean = false): String {
        val value = if (getType(column) == Cursor.FIELD_TYPE_STRING) getString(column) else null
        return value?.takeUnless { it.isEmpty() || !allowWhitespace && it.isBlank() }
            ?: throw IOException("文件提供方返回了无效的目录条目")
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("项目导入已取消")
    }

    private companion object {
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
        )
    }
}
