@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

import platform.Foundation.NSTemporaryDirectory
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class LocalDirectoryRefreshTest {
    @Test
    fun unavailableFolderIsOnlyToleratedOnFirstOpen() {
        val missing = NSTemporaryDirectory() + "/missing-${Uuid.random()}"
        assertTrue(IOSPlatform.listFiles(missing).isEmpty())
        assertFails { IOSPlatform.listFilesForRefresh(missing) }
    }
}
