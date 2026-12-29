package com.alpha.showcase.common.repo

import com.alpha.showcase.common.networkfile.storage.remote.Smb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SmbDirectoryListingTest {
    private val source = Smb(host = "nas", port = 445, user = "", passwd = "", name = "photos", path = "/media")
    private val root = """{"ok":true,"entries":[
        {"name":"one.jpg","isDirectory":false,"size":5,"lastWriteTimeMillis":100},
        {"name":"child","isDirectory":true,"size":0,"lastWriteTimeMillis":0}
    ]}"""
    private val emitted = mutableListOf<String>()

    private suspend fun scan(list: (String) -> String): Long =
        streamSmbDirectory(source, "media", "", recursive = true, filter = null, batchSize = 1,
            onBatch = { files -> emitted.addAll(files.map { it.path }) },
            listDirectory = { path -> Json.decodeFromString<SmbBridgeResponse>(list(path)).directoryEntries() },
        )

    @Test fun missingEntriesInChildCannotCommitPartialTraversal() = runTest {
        assertFailsWith<IllegalStateException> {
            scan { if (it.isEmpty()) root else """{"ok":true}""" }
        }
        assertEquals(listOf("smb://nas:445/media/one.jpg"), emitted)
    }

    @Test fun failedSubdirectoryAbortsAfterEarlierBatch() = runTest {
        assertFailsWith<IllegalStateException> {
            scan { path ->
                if (path.isEmpty()) root
                else """{"ok":false,"error":"disconnected","entries":[]}"""
            }
        }
        assertEquals(listOf("smb://nas:445/media/one.jpg"), emitted)
    }

    @Test fun malformedEntryCannotMasqueradeAsADeletedPhoto() = runTest {
        assertFailsWith<IllegalStateException> {
            scan { if (it.isEmpty()) root.replace("one.jpg", "") else """{"ok":true,"entries":[]}""" }
        }
    }

    @Test fun explicitEmptyListingIsAuthoritative() = runTest {
        assertEquals(0L, scan { """{"ok":true,"entries":[]}""" })
        assertEquals(1L, scan { if (it.isEmpty()) root else """{"ok":true,"entries":[]}""" })
        assertEquals(listOf("smb://nas:445/media/one.jpg"), emitted)
    }

    @Test fun cancellationDuringChildReadPropagates() = runTest {
        assertFailsWith<CancellationException> {
            scan { if (it.isEmpty()) root else throw CancellationException("left playback") }
        }
    }
}
