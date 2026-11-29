package com.cordiact.app.file

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.cordiact.core.development.ProjectDirectoryEntry
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AndroidProjectDirectorySourceTest {
    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private val tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT)

    @Test
    fun readsNamesAndBytesUsingTheSelectedTreeAndOpaqueDocumentIds() {
        val fileId = "primary:Projects/Sample src.kt"
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, ROOT)
        val listUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, ROOT)
        val fileUri = DocumentsContract.buildDocumentUriUsingTree(tree, fileId)
        val listing = MatrixCursor(PROJECTION).apply {
            addRow(arrayOf<Any>(fileId, "src.kt", "text/plain", 0))
            addRow(arrayOf<Any>("folder-id", "tests", Document.MIME_TYPE_DIR, 0))
        }
        provider { uri ->
            when (uri) {
                rootUri -> MatrixCursor(PROJECTION).apply {
                    addRow(arrayOf<Any>(ROOT, "Sample project", Document.MIME_TYPE_DIR, 0))
                }
                listUri -> listing
                else -> error("Unexpected query $uri")
            }
        }
        shadowOf(resolver).registerInputStream(fileUri, "source".byteInputStream())
        val source = AndroidProjectDirectorySource(resolver, tree)

        assertEquals(ROOT, source.rootId)
        assertEquals("Sample project", source.rootName)
        val entries = mutableListOf<ProjectDirectoryEntry>()
        source.forEachChild(source.rootId) { entries.add(it) }
        assertEquals(
            listOf(ProjectDirectoryEntry(fileId, "src.kt", false), ProjectDirectoryEntry("folder-id", "tests", true)),
            entries,
        )
        assertEquals("source", source.openFile(fileId).bufferedReader().use { it.readText() })
        assertTrue(listing.isClosed)
    }

    @Test
    fun rejectsProviderResultsThatWouldLoseFilesFromTheImport() {
        val partial = MatrixCursor(PROJECTION).apply {
            setExtras(Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) })
        }
        val invalid = listOf(
            partial,
            MatrixCursor(PROJECTION).apply {
                addRow(arrayOf<Any>("id", "virtual", "text/plain", Document.FLAG_VIRTUAL_DOCUMENT))
            },
            MatrixCursor(PROJECTION).apply { addRow(arrayOf<Any?>("id", null, "text/plain", 0)) },
        )
        for (cursor in invalid) {
            provider { cursor }
            val source = AndroidProjectDirectorySource(resolver, tree)
            assertThrows(IOException::class.java) { source.forEachChild(source.rootId) { error("Invalid entry was visited") } }
            assertTrue(cursor.isClosed)
        }
        provider { null }
        val source = AndroidProjectDirectorySource(resolver, tree)
        assertThrows(IOException::class.java) { source.forEachChild(source.rootId) { error("Missing entry was visited") } }
    }

    @Test
    fun rejectsSingleDocumentUrisAndClosesCursorWhenCancelled() {
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, ROOT)
        assertThrows(IllegalArgumentException::class.java) { AndroidProjectDirectorySource(resolver, document) }

        val listing = MatrixCursor(PROJECTION).apply { addRow(arrayOf<Any>("id", "test", "text/plain", 0)) }
        provider { listing }
        val source = AndroidProjectDirectorySource(resolver, tree)
        try {
            assertThrows(InterruptedException::class.java) {
                source.forEachChild(source.rootId) { Thread.currentThread().interrupt() }
            }
        } finally {
            Thread.interrupted()
        }
        assertTrue(listing.isClosed)
    }

    private fun provider(read: (Uri) -> Cursor?) {
        ShadowContentResolver.registerProviderInternal(AUTHORITY, object : ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor? = read(uri)
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri = error("Read-only provider")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Read-only provider")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = error("Read-only provider")
        })
    }

    private companion object {
        const val ROOT = "primary:Projects/Sample"
        const val AUTHORITY = "com.cordiact.app.test.projects"
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
        )
    }
}
