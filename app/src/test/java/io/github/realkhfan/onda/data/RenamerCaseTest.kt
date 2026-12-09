package io.github.realkhfan.onda.data

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import io.github.realkhfan.onda.core.FileNames
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

/** The phone's storage ignores case, like Android's own: "Takayan - X.m4a" → "takayan - X.m4a" must still be renamed (it wasn't). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RenamerCaseTest {
    /** Like Android's storage provider: names are found without case, and a name that's taken becomes "name (1)". */
    class Storage : DocumentsProvider() {
        val files = mutableListOf("primary:Music/Takayan - Bad Example.m4a", "primary:Music/Glass.mp3", "primary:Music/Dunes - Glass.mp3")
        private fun find(id: String) = files.firstOrNull { it.equals(id, ignoreCase = true) }
        override fun onCreate() = true
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf("root_id"))
        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
            MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID)).apply { find(documentId)?.let { addRow(arrayOf(documentId)) } ?: throw FileNotFoundException(documentId) }
        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor = MatrixCursor(arrayOf("x"))
        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = throw FileNotFoundException()
        override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith(parentDocumentId)
        override fun renameDocument(documentId: String, displayName: String): String {
            val i = files.indexOf(documentId).takeIf { it >= 0 } ?: throw FileNotFoundException(documentId)
            val folder = documentId.substringBeforeLast('/')
            var target = "$folder/$displayName"
            var n = 1
            while (find(target) != null) target = "$folder/${displayName.substringBeforeLast('.')} (${n++}).${displayName.substringAfterLast('.')}"
            files[i] = target
            return target
        }
    }

    @Test fun aNameDifferingOnlyInCaseIsRenamedAndATakenOneIsLeft() {
        val auth = "test.storage"
        // A documents provider must be exported, grant URI permissions and be guarded by MANAGE_DOCUMENTS, as Android's is.
        val info = android.content.pm.ProviderInfo().apply {
            authority = auth; exported = true; grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS; writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        val storage = Robolectric.buildContentProvider(Storage::class.java).create(info).get()
        val tree = DocumentsContract.buildTreeDocumentUri(auth, "primary:Music")
        fun uri(doc: String) = DocumentsContract.buildDocumentUriUsingTree(tree, doc).toString()
        val ctx = RuntimeEnvironment.getApplication()
        val r = kotlinx.coroutines.runBlocking {
            Renamer.apply(ctx, listOf(
                FileNames.Rename(uri("primary:Music/Takayan - Bad Example.m4a"), "Takayan - Bad Example.m4a", "takayan - Bad example.m4a"),
                FileNames.Rename(uri("primary:Music/Glass.mp3"), "Glass.mp3", "Dunes - Glass.mp3"), // that name is taken: left for your backup
            ))
        }
        assertEquals(1, r.renamed)
        assertEquals(listOf("Glass.mp3"), r.failed)
        assertEquals(listOf("primary:Music/takayan - Bad example.m4a", "primary:Music/Glass.mp3", "primary:Music/Dunes - Glass.mp3"), storage.files)
        assertEquals(listOf("takayan - Bad example.m4a" to "Takayan - Bad Example.m4a"), r.undo.map { it.from to it.to })
    }
}
