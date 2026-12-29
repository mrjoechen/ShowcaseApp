package com.alpha.showcase.common

import com.alpha.showcase.common.networkfile.storage.remote.Ftp
import com.alpha.showcase.common.networkfile.storage.remote.Sftp
import com.alpha.showcase.common.networkfile.util.RConfig
import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import java.util.Calendar
import java.util.Vector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FtpSourceConcurrencyTest {
    private val ftp = Ftp(host = "old", name = "photos", user = "guest", passwd = "")

    @BeforeTest fun setup() {
        RConfig.initEnCryptAndDecrypt({ it }, { it }, { it }, { it })
    }

    @Test fun missingFtpTimestampKeepsTheSamePhotoAcrossRefreshAndBrowsing() = runBlocking {
        val repo = photoListing(size = 123, modified = null)
        val first = repo.getItems(ftp).getOrThrow().single()
        assertEquals("", first.modTime)
        val snapshots = listOf(
            repo.getItems(ftp).getOrThrow().single(),
            repo.getItems(ftp, recursive = true).getOrThrow().single(),
            repo.getFileDirItems(ftp).getOrThrow().single(),
        )
        for (file in snapshots) {
            assertEquals(first, file)
            assertEquals(networkImageCacheKey(first), networkImageCacheKey(file))
        }
    }

    @Test fun ftpCacheKeyTracksSizeAndReportedModificationTime() = runBlocking {
        suspend fun photo(size: Long, modified: Long?) =
            photoListing(size, modified).getItems(ftp, recursive = true).getOrThrow().single()

        val undated = photo(123, null)
        val resized = photo(124, null)
        assertEquals("", resized.modTime)
        assertNotEquals(networkImageCacheKey(undated), networkImageCacheKey(resized))
        val dated = photo(124, 1_700_000_000_000L)
        assertEquals("1700000000000", dated.modTime)
        assertEquals(dated, photo(124, 1_700_000_000_000L))
        assertNotEquals(networkImageCacheKey(resized), networkImageCacheKey(dated))
        assertNotEquals(networkImageCacheKey(dated), networkImageCacheKey(photo(124, 1_700_000_001_000L)))
    }

    private fun photoListing(size: Long, modified: Long?) = NativeFtpSourceRepo {
        ScriptedFtp {
            226 to arrayOf(FTPFile().apply {
                name = "still.jpg"
                type = FTPFile.FILE_TYPE
                this.size = size
                timestamp = modified?.let { millis -> Calendar.getInstance().apply { timeInMillis = millis } }
            })
        }
    }

    @Test fun failedLoginDoesNotStartAnFtpListing() = runBlocking {
        val client = ScriptedFtp(loginAccepted = false)
        val result = NativeFtpSourceRepo { client }.getItems(ftp)
        assertTrue(result.isFailure)
        assertTrue(client.paths.isEmpty())
    }

    @Test fun rejectedSubdirectoryDiscardsTheWholeFtpListing() = runBlocking {
        val client = ScriptedFtp { path ->
            if (path == "/") {
                226 to arrayOf(
                    FTPFile().apply { name = "visible.jpg"; type = FTPFile.FILE_TYPE },
                    FTPFile().apply { name = "unreadable"; type = FTPFile.DIRECTORY_TYPE },
                )
            } else 550 to emptyArray()
        }
        val result = NativeFtpSourceRepo { client }.getItems(ftp, recursive = true)
        assertEquals(listOf("/", "/unreadable"), client.paths)
        assertTrue(result.isFailure)
    }

    @Test fun interruptedFtpTransferRejectsAlreadyParsedFiles() = runBlocking {
        val client = ScriptedFtp {
            426 to arrayOf(FTPFile().apply { name = "partial.jpg"; type = FTPFile.FILE_TYPE })
        }
        assertTrue(NativeFtpSourceRepo { client }.getItems(ftp).isFailure)
    }

    @Test fun confirmedEmptyFtpDirectoryIsSuccessful() = runBlocking {
        val client = ScriptedFtp { 226 to emptyArray() }
        assertTrue(NativeFtpSourceRepo { client }.getItems(ftp).getOrThrow().isEmpty())
        assertEquals(listOf("/"), client.paths)
    }

    @Test fun cancelledFtpRefreshOnlyClosesItsOwnConnection() {
        val connections = Connections()
        val repo = NativeFtpSourceRepo { ScriptedFtp(connections.next()) }
        connections.switchSource(
            refresh = { repo.getItems(ftp, recursive = true, filter = null) },
            browse = { repo.getFileDirItems(ftp.copy(host = "new")).getOrThrow() },
        )
    }

    @Test fun cancelledSftpRefreshOnlyClosesItsOwnChannel() {
        val source = Sftp(host = "old", name = "photos", user = "guest", passwd = "")
        val connections = Connections()
        val repo = NativeSftpSourceRepo { _, _ -> ScriptedSftp(connections.next()) }
        connections.switchSource(
            refresh = { repo.getItems(source, recursive = true, filter = null) },
            browse = { repo.getFileDirItems(source.copy(host = "new")).getOrThrow() },
        )
    }

    private class Connections {
        private val old = Listing()
        private val new = Listing()
        private val pending = listOf(old, new).iterator()
        fun next() = pending.next()

        fun switchSource(refresh: suspend () -> Unit, browse: suspend () -> Unit) = runBlocking {
            withTimeout(5_000) {
                var returnedAfterCancel = false
                val first = launch {
                    refresh()
                    returnedAfterCancel = true
                }
                try {
                    old.started.await()
                    first.cancel()
                    val second = async { browse() }
                    new.started.await()
                    old.release.countDown()
                    first.join()
                    assertTrue(old.closed)
                    assertFalse(new.closed)
                    assertFalse(returnedAfterCancel)
                    new.release.countDown()
                    second.await()
                    assertTrue(new.closed)
                } finally {
                    old.release.countDown()
                    new.release.countDown()
                }
            }
        }
    }

    private class Listing {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        @Volatile var closed = false

        fun read() {
            started.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            check(!closed)
        }
    }

    private class ScriptedFtp(
        private val listing: Listing? = null,
        private val loginAccepted: Boolean = true,
        private val replyFor: (String) -> Pair<Int, Array<FTPFile>> = { 226 to emptyArray() },
    ) : FTPClient() {
        val paths = mutableListOf<String>()
        override fun connect(hostname: String, port: Int) = Unit
        override fun login(username: String, password: String) = loginAccepted
        override fun setFileType(fileType: Int) = true
        override fun sendCommand(command: String) = 200
        override fun listFiles(pathname: String): Array<FTPFile> {
            paths.add(pathname)
            listing?.read()
            val (code, files) = replyFor(pathname)
            _replyCode = code
            return files
        }
        override fun logout() = true
        override fun disconnect() { listing?.closed = true }
    }

    private class ScriptedSftp(private val listing: Listing) : ChannelSftp() {
        override fun connect(timeout: Int) = Unit
        override fun setFilenameEncoding(encoding: String) = Unit
        override fun ls(path: String): Vector<LsEntry> {
            listing.read()
            return Vector()
        }
        override fun exit() {
            super.exit() // Remove this channel from JSch's process-wide pool.
            listing.closed = true
        }
    }
}
