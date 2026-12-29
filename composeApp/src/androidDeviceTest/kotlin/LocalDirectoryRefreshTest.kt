import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LocalDirectoryRefreshTest {
    private val tree = DocumentsContract.buildTreeDocumentUri("test.documents", "root")

    private fun listing() = MatrixCursor(arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    ))

    @Test
    fun refreshRejectsPartialResultsWhileInitialOpenCanShowReadableFiles() {
        for (status in listOf(
            Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) },
            Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Offline") },
        )) {
            fun partial() = listing().apply {
                addRow(arrayOf("one.jpg", "image/jpeg"))
                setExtras(status)
            }
            assertEquals(1, AndroidPlatform.readDocumentDirectory(tree, partial(), requireComplete = false).size)
            val cursor = partial()
            assertFailsWith<IllegalStateException> {
                AndroidPlatform.readDocumentDirectory(tree, cursor, requireComplete = true)
            }
            assertTrue(cursor.isClosed)
        }
    }

    @Test
    fun refreshRejectsErrorsReportedWhileReadingRows() {
        val cursor = object : MatrixCursor(arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )) {
            override fun onMove(oldPosition: Int, newPosition: Int): Boolean {
                setExtras(Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Interrupted") })
                return true
            }
        }
        cursor.addRow(arrayOf("one.jpg", "image/jpeg"))
        assertFailsWith<IllegalStateException> {
            AndroidPlatform.readDocumentDirectory(tree, cursor, requireComplete = true)
        }
        assertTrue(cursor.isClosed)
    }

    @Test
    fun onlyAnExplicitlyEmptyListingCanRemoveAllPhotos() {
        assertTrue(AndroidPlatform.readDocumentDirectory(tree, listing(), requireComplete = true).isEmpty())
        for (cursor in listOf(
            null,
            MatrixCursor(emptyArray()),
            listing().apply { addRow(arrayOf(null, "image/jpeg")) },
            listing().apply { addRow(arrayOf("child", null)) },
        )) {
            assertFailsWith<IllegalStateException> {
                AndroidPlatform.readDocumentDirectory(tree, cursor, requireComplete = true)
            }
        }
    }
}
