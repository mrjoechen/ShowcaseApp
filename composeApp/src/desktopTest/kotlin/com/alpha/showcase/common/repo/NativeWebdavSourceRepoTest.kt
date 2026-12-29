package com.alpha.showcase.common.repo

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.common.cache.CacheSyncStatus
import com.alpha.showcase.common.cache.NetworkFileCacheService
import com.alpha.showcase.common.cache.SourceCacheDatabase
import com.alpha.showcase.common.networkfile.storage.remote.WebDav
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.ui.play.PlayViewModel
import com.alpha.showcase.common.ui.play.PlaybackSlots
import com.alpha.showcase.common.ui.play.UrlWithAuth
import com.alpha.showcase.common.ui.play.cachePathCandidates
import com.alpha.showcase.common.ui.settings.SortRule
import com.alpha.showcase.common.ui.vm.UiState
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** WebDAV mounted under /dav with 405 everywhere else, like OpenList/AList. */
class NativeWebdavSourceRepoTest {

    private lateinit var server: HttpServer
    private val requestedPaths = CopyOnWriteArrayList<String>()
    private val repo = NativeWebdavSourceRepo()
    @Volatile private var rootItems = listOf(collection("/dav/photos/"))
    @Volatile private var photos = listOf(file("/dav/photos/a.jpg"))

    @BeforeTest
    fun setUp() {
        RConfig.initEnCryptAndDecrypt({ it }, { it }, { it }, { it })
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.rawPath
                requestedPaths += path
                val body = when (path.trimEnd('/')) {
                    "/dav" -> multistatus(collection("/dav/"), *rootItems.toTypedArray())
                    "/dav/photos" -> multistatus(collection("/dav/photos/"), *photos.toTypedArray())
                    else -> null
                }
                if (body == null) {
                    exchange.sendResponseHeaders(405, -1)
                } else {
                    val bytes = body.toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/xml; charset=utf-8")
                    exchange.sendResponseHeaders(207, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                exchange.close()
            }
            start()
        }
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
    }

    private fun webDav(path: String) = WebDav(
        url = "http://127.0.0.1:${server.address.port}/dav",
        user = "user",
        passwd = "password",
        name = "dav",
        path = path,
    )

    @Test
    fun folderPickerListsAndNavigatesUnderTheUrlPath() = runBlocking {
        val root = repo.getFileDirItems(webDav("/")).getOrThrow()
        assertEquals(listOf("/photos"), root.map { it.path })
        assertTrue(root.single().isDirectory)

        val photos = repo.getFileDirItems(webDav(root.single().path)).getOrThrow()
        assertEquals(listOf("/photos/a.jpg"), photos.map { it.path })
        assertTrue("/" !in requestedPaths, "requests must stay under /dav, got $requestedPaths")
    }

    @Test
    fun recursiveAndFlatListingResolvePathAgainstTheUrlPath() = runBlocking {
        val recursive = repo.getItems(webDav("/"), recursive = true, filter = null).getOrThrow()
        // Playback joins these server-absolute hrefs onto the origin.
        assertEquals(listOf("/dav/photos/a.jpg"), recursive.map { it.path })

        val flat = repo.getItems(webDav("/photos"), recursive = false, filter = null).getOrThrow()
        assertEquals(listOf("/dav/photos/a.jpg"), flat.map { it.path })
    }

    @Test
    fun rootUrlRetainsAuthorityAndCachePathDuringConversion() = runBlocking {
        val api = webDav("/photos")
        val file = repo.getItems(api, false, null).getOrThrow().single()
        val root = api.copy(url = api.url.removeSuffix("dav"))
        val item = PlayViewModel().convertNetworkFiles(root, listOf(file)).single() as UrlWithAuth
        assertEquals("${root.url}dav/photos/a.jpg", item.url)
        assertTrue(file.path in cachePathCandidates(root, item))
    }

    @Test
    fun incompleteWebDavScansKeepThePlaybackPinUntilACompleteRefresh() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        val cache = NetworkFileCacheService(db)
        try {
            val source = webDav("/")
            val manager = RepoManager(cacheService = cache)
            val folder = collection("/dav/photos/")
            rootItems = listOf(file("/dav/a.jpg"), folder)
            photos = listOf(file("/dav/photos/b.jpg"))
            val info = checkNotNull(manager.ensureCacheReady(source, recursive = true).getOrThrow())
            info.syncCompletion.await()
            val version = checkNotNull(manager.resolveCommittedSyncVersion(info))
            val result = PlayViewModel(manager).getPagedImageFileInfo(
                source, recursive = true, sortRule = SortRule.NameAsc.value, coroutineScope = this,
            )
            val paging = (result as UiState.Content).data
            val page = paging.loadedPages().getValue(0)
            val revision = paging.pagesRevision
            assertEquals(listOf("a.jpg", "b.jpg"), page.map { (it as UrlWithAuth).url.substringAfterLast('/') })
            val slots = PlaybackSlots(paging, 1)
            slots.index = 1

            suspend fun assertFailedScanPreservesPlayback() {
                requestedPaths.clear()
                withTimeout(10_000) { paging.refreshSource() }
                assertTrue(requestedPaths.isNotEmpty())
                assertIs<CacheSyncStatus.Failed>(cache.syncStatus.replayCache.single())
                assertEquals(version, manager.resolveCommittedSyncVersion(info))
                assertEquals(2, db.cachedItemDao().countBySource(info.sourceType, info.sourceKey))
                assertEquals(0, paging.generation)
                assertEquals(revision, paging.pagesRevision)
                assertSame(page, paging.loadedPages().getValue(0))
                assertEquals(1, paging.locate(page[1]))
                slots.reconcile()
                assertSame(page[1], slots.items.single())
            }

            // Flush a complete batch to SQLite before the nested PROPFIND fails.
            rootItems = List(205) { file("/dav/staged-$it.jpg") } + folder
            val staged = AtomicInteger()
            val unavailable = server.createContext("/dav/photos") { exchange ->
                requestedPaths += exchange.requestURI.rawPath
                val progress = cache.syncStatus.replayCache.singleOrNull() as? CacheSyncStatus.Syncing
                staged.set(progress?.itemsSoFar ?: 0)
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
            assertFailedScanPreservesPlayback()
            assertTrue(staged.get() >= 200)
            server.removeContext(unavailable)

            val disconnected = server.createContext("/dav") { exchange ->
                requestedPaths += exchange.requestURI.rawPath
                exchange.close() // Drop the transport without sending any HTTP response.
            }
            assertFailedScanPreservesPlayback()
            server.removeContext(disconnected)

            // A 207 may still lack the child's type. Treating it as a regular
            // file would silently remove the entire photos subtree from playback.
            val added = file("/dav/c.jpg")
            rootItems = listOf(added, response("/dav/photos/", "<D:resourcetype/>", "403 Forbidden"))
            assertFailedScanPreservesPlayback()

            rootItems = listOf(added, folder)
            paging.refreshSource()
            withTimeout(5_000) { while (paging.generation == 0) delay(5) }
            assertTrue(checkNotNull(manager.resolveCommittedSyncVersion(info)) > version)
            assertEquals(2, paging.size)
            assertNull(paging.locate(page[0]))
            assertEquals(0, paging.locate(page[1]))
            assertTrue((paging.peekLoaded(1) as UrlWithAuth).url.endsWith("/dav/c.jpg"))
            slots.reconcile()
            assertEquals(0, slots.index)
            assertSame(page[1], slots.items.single())
            paging.refreshSource()
            assertEquals(1, paging.generation)
            slots.advance()
            assertSame(paging.peekLoaded(1), slots.items.single())
        } finally {
            cache.shutdownBackgroundRefreshes()
            db.close()
        }
    }

    @Test
    fun addingFilesBeforeTwoPageBoundariesPreservesTheEntireRandomSequence() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        val cache = NetworkFileCacheService(db)
        try {
            val source = webDav("/photos")
            val manager = RepoManager(cacheService = cache)
            photos = List(425) { file("/dav/photos/${it + 1000}.jpg") }
            checkNotNull(manager.ensureCacheReady(source, false).getOrThrow()).syncCompletion.await()
            val result = PlayViewModel(manager).getPagedImageFileInfo(
                source, sortRule = SortRule.Random.value, coroutineScope = this,
            )
            val paging = (result as UiState.Content).data
            paging.preload(200)
            paging.preload(400)
            withTimeout(5_000) { while (paging.peekLoaded(200) == null || paging.peekLoaded(400) == null) delay(5) }
            val before = paging.getRange(0, 425)
            val slots = PlaybackSlots(paging, 1)
            slots.index = 199
            photos = photos.reversed() + List(37) { file("/dav/photos/0$it.jpg") }
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 462) delay(5) }
            val after = paging.getRange(0, paging.size)
            assertEquals(after.size, after.distinct().size)
            assertTrue(before == after.filter { it in before }, "survivors changed order across pages")
            slots.reconcile()
            assertSame(before[199], slots.items.single())
            assertEquals(slots.index, paging.locate(before[199]))

            val removed = listOf(after.first()) + after.slice(slots.index..slots.index + 2)
            val successor = after[slots.index + 3]
            val removedHrefs = removed.map { "<D:href>/dav/photos/${(it as UrlWithAuth).url.substringAfter("/photos/")}</D:href>" }
            photos = photos.filterNot { xml -> removedHrefs.any { it in xml } }
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 458) delay(5) }
            slots.reconcile()
            assertSame(successor, slots.items.single())
            assertTrue(after - removed.toSet() == paging.getRange(0, paging.size))
        } finally {
            cache.shutdownBackgroundRefreshes()
            db.close()
        }
    }

    @Test
    fun deletedRunCrossesUnloadedPagesAndContinuesAtTheOldSuccessor() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        val cache = NetworkFileCacheService(db)
        try {
            val source = webDav("/photos")
            val manager = RepoManager(cacheService = cache)
            val original = List(650) { file("/dav/photos/${it + 1000}.jpg") }
            photos = original
            checkNotNull(manager.ensureCacheReady(source, false).getOrThrow()).syncCompletion.await()
            val result = PlayViewModel(manager).getPagedImageFileInfo(
                source, sortRule = SortRule.NameAsc.value, coroutineScope = this,
            )
            val paging = (result as UiState.Content).data
            val slots = PlaybackSlots(paging, 1)
            slots.index = 198
            val shown = slots.items.single()
            // Skip 212 deleted rows, with another deletion and 420 insertions
            // before the visible window. Both versions of the next page are cold.
            photos = List(420) { file("/dav/photos/0$it.jpg") } +
                original.filterIndexed { i, _ -> i != 0 && i !in 198..409 }
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 857) delay(5) }
            slots.reconcile()
            assertSame(shown, slots.items.single())
            assertEquals(617, slots.index)
            withTimeout(5_000) { while (paging.peekLoaded(617) == null) delay(5) }
            slots.reconcile()
            assertTrue((slots.items.single() as UrlWithAuth).url.endsWith("/1410.jpg"))
            slots.advance()
            assertTrue((slots.items.single() as UrlWithAuth).url.endsWith("/1411.jpg"))
        } finally {
            cache.shutdownBackgroundRefreshes()
            db.close()
        }
    }

    @Test
    fun playbackRefreshesAgainstCommittedWebDavChangesWithoutResettingTheLoadedWindow() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        val cache = NetworkFileCacheService(db)
        try {
            val manager = RepoManager(cacheService = cache)
            val source = webDav("/photos")
            val initial = List(215) { file("/dav/photos/${it + 100}.jpg") }
            photos = initial
            val info = checkNotNull(manager.ensureCacheReady(source, false).getOrThrow())
            info.syncCompletion.await()
            val viewModel = PlayViewModel(manager)
            val result = viewModel.getPagedImageFileInfo(
                source, sortRule = SortRule.NameAsc.value, coroutineScope = this,
            )
            val paging = (result as UiState.Content).data
            paging.preload(203)
            withTimeout(5_000) { while (paging.peekLoaded(203) == null) delay(5) }
            val shown = paging.peekLoaded(203) as UrlWithAuth
            val first = paging.peekLoaded(0) as UrlWithAuth
            val revision = paging.pagesRevision

            // The order returned by PROPFIND is not the playback order. Repeated
            // identical commits must also advance the pin before grace expiry.
            photos = initial.reversed()
            repeat(2) { paging.refreshSource() }
            assertEquals(0, paging.generation)
            assertEquals(revision, paging.pagesRevision)
            assertEquals(203, paging.locate(shown))
            assertEquals(3, requestedPaths.size)

            photos = initial + file("/dav/photos/000.jpg")
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 216) delay(5) }
            assertSame(shown, paging.peekLoaded(204))
            assertSame(first, paging.peekLoaded(1))
            assertEquals(204, paging.indexOfLoaded(shown))
            assertTrue((paging.peekLoaded(0) as UrlWithAuth).url.endsWith("/000.jpg"))

            // Same count, one replacement and one file modified in place.
            photos = listOf(file("/dav/photos/100.jpg", etag = "v2")) + initial.drop(1) +
                file("/dav/photos/999.jpg")
            paging.refreshSource()
            withTimeout(5_000) { while (paging.generation < 2) delay(5) }
            assertSame(shown, paging.peekLoaded(203))
            assertNotEquals(first.cacheKey, (paging.peekLoaded(0) as UrlWithAuth).cacheKey)
            assertTrue((paging.peekLoaded(215) as UrlWithAuth).url.endsWith("/999.jpg"))

            val slots = PlaybackSlots(paging, 1)
            slots.index = 203
            val successor = paging.peekLoaded(206)
            photos = photos.filterIndexed { i, _ -> i != 0 && i !in 203..205 }
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 212) delay(5) }
            slots.reconcile()
            assertEquals(202, slots.index)
            assertSame(successor, slots.items.single())

            // The last surviving old neighbour wraps past a newly inserted first row.
            val firstSurvivor = paging.peekLoaded(1)
            photos = listOf(file("/dav/photos/000.jpg")) + photos.subList(1, 202)
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 202) delay(5) }
            slots.reconcile()
            assertSame(firstSurvivor, slots.items.single())

            photos = emptyList()
            paging.refreshSource()
            withTimeout(5_000) { while (!paging.isEmpty) delay(5) }
            photos = listOf(file("/dav/photos/new.jpg"))
            paging.refreshSource()
            withTimeout(5_000) { while (paging.size != 1) delay(5) }
            assertTrue((paging.peekLoaded(0) as UrlWithAuth).url.endsWith("/new.jpg"))
        } finally {
            cache.shutdownBackgroundRefreshes()
            db.close()
        }
    }

    private fun multistatus(vararg responses: String) =
        """<D:multistatus xmlns:D="DAV:">${responses.joinToString("")}</D:multistatus>"""

    private fun collection(href: String) = response(href, "<D:resourcetype><D:collection/></D:resourcetype>")

    private fun file(href: String, etag: String = "v1") = response(
        href,
        "<D:resourcetype/><D:getcontenttype>image/jpeg</D:getcontenttype><D:getcontentlength>3</D:getcontentlength>" +
            "<D:getetag>$etag</D:getetag>",
    )

    private fun response(href: String, props: String, status: String = "200 OK") =
        """<D:response><D:href>$href</D:href><D:propstat><D:prop>$props</D:prop>""" +
            """<D:status>HTTP/1.1 $status</D:status></D:propstat></D:response>"""
}
