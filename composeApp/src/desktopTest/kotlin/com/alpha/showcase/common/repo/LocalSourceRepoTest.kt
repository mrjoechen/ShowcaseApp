package com.alpha.showcase.common.repo

import Platform
import com.alpha.showcase.common.networkfile.model.LocalFile
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Local
import com.alpha.showcase.common.ui.play.PlayViewModel
import com.alpha.showcase.common.ui.play.PlaybackSlots
import com.alpha.showcase.common.ui.settings.SortRule
import com.alpha.showcase.common.ui.vm.UiState
import getPlatform
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalSourceRepoTest {
    private lateinit var root: Path
    private lateinit var source: Local
    private val repository = RepoManager(
        defaultCacheServiceProvider = { error("Local folders must not use the network cache") },
    )

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("showcase-local-recursive-")
        source = Local(name = "local-recursive", path = root.toString())
        Files.createDirectories(root.resolve("child/grandchild"))
        Files.createDirectories(root.resolve("empty"))
        for (path in listOf("root.jpg", "child/child.jpg", "child/grandchild/deep.jpg", "child/notes.txt")) {
            Files.write(root.resolve(path), byteArrayOf(1, 2, 3))
        }
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun concurrentRefreshesCannotPublishAnOlderDirectoryAfterANewerOne() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val platform = object : Platform by getPlatform() {
            override fun listFilesForRefresh(path: String): List<LocalFile> {
                val scan = calls.incrementAndGet()
                if (scan == 1) {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return listOf(LocalFile("/$scan.jpg", "$scan.jpg", false, 1, "image/jpeg", "1"))
            }
        }
        val manager = RepoManager(localSourceRepo = LocalSourceRepo { platform })
        withTimeout(10_000) {
            val result = PlayViewModel(manager).getPagedImageFileInfo(source, coroutineScope = this)
            val items = (result as UiState.Content).data
            val first = async { items.refreshSource() }
            entered.await()
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                items.refreshSource()
                items[0]
            }
            release.countDown()
            first.await()
            assertEquals("/2.jpg", next.await())
            assertEquals("/2.jpg", items[0])
        }
    }

    @Test
    fun incompleteDirectoryRefreshPreservesPlaybackUntilACompleteScan() = runTest {
        val desktop = getPlatform()
        var unavailable: Path? = root.resolve("child/grandchild")
        val platform = object : Platform by desktop {
            // Mobile providers may offer a best-effort listing on first open.
            override fun listFiles(path: String): List<LocalFile> =
                if (path == unavailable?.toString()) emptyList() else desktop.listFiles(path)

            override fun listFilesForRefresh(path: String): List<LocalFile> {
                check(path != unavailable?.toString()) { "Directory unavailable" }
                return desktop.listFiles(path)
            }
        }
        val manager = RepoManager(localSourceRepo = LocalSourceRepo { platform })
        val result = PlayViewModel(manager).getPagedImageFileInfo(
            source, recursive = true, sortRule = SortRule.NameAsc.value, coroutineScope = backgroundScope,
        )
        val items = (result as UiState.Content).data
        fun snapshot() = items.getRange(0, items.size)
        val initial = listOf("child/child.jpg", "root.jpg").map { root.resolve(it).toString() }
        assertEquals(initial, snapshot())

        suspend fun refresh() {
            items.refreshSource()
            testScheduler.runCurrent()
        }
        Files.write(root.resolve("new.jpg"), byteArrayOf(4))
        unavailable = root.resolve("child")
        refresh()
        assertEquals(0, items.generation)
        assertEquals(initial, snapshot())

        unavailable = root
        refresh()
        assertEquals(0, items.generation)
        assertEquals(initial, snapshot())

        unavailable = null
        refresh()
        assertEquals(1, items.generation)
        val expected = listOf("child/child.jpg", "child/grandchild/deep.jpg", "new.jpg", "root.jpg")
        assertEquals(expected.map { root.resolve(it).toString() }, snapshot())

        for (path in expected + listOf("child/notes.txt", "child/grandchild", "child", "empty")) {
            Files.delete(root.resolve(path))
        }
        refresh()
        assertEquals(2, items.generation)
        assertTrue(items.isEmpty)
    }

    @Test
    fun playbackCanRefreshARecursiveFolderWithoutUsingTheNetworkDatabase() = runTest {
        val result = PlayViewModel(repository).getPagedImageFileInfo(
            source, recursive = true, sortRule = SortRule.NameDesc.value, coroutineScope = backgroundScope,
        )
        val items = (result as UiState.Content).data
        val first = items.peekLoaded(0)
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(0, items.generation)
        Files.write(root.resolve("child/new.jpg"), byteArrayOf(4))
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(4, items.size)
        assertEquals(first, items.peekLoaded(0))
        assertEquals(root.resolve("child/new.jpg").toString(), items.peekLoaded(1))

        val slots = PlaybackSlots(items, 1)
        slots.index = 1
        val successor = items.peekLoaded(2)
        Files.delete(root.resolve("root.jpg"))
        Files.delete(root.resolve("child/new.jpg"))
        items.refreshSource()
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals(successor, slots.items.single())
    }

    @Test
    fun recursiveLoadIncludesAllLevelsEvenWhenFilterRejectsDirectories() = runBlocking {
        val files = loadImages(recursive = true)

        assertEquals(setOf("root.jpg", "child/child.jpg", "child/grandchild/deep.jpg"), relativePaths(files))
        assertTrue(files.all { it.remote == source })
        assertTrue(files.all { it.size == 3L })
    }

    @Test
    fun disablingRecursionListsOnlyTheSelectedFolder() = runBlocking {
        assertEquals(setOf("root.jpg"), relativePaths(loadImages(recursive = false)))
    }

    @Test
    fun togglingRecursionReloadsTheSameSourceWithoutClearingCaches() = runBlocking {
        assertEquals(null, repository.ensureCacheReady(source, recursive = false).getOrThrow())
        assertEquals(setOf("root.jpg"), relativePaths(loadImages(recursive = false)))

        Files.write(root.resolve("child/new.jpg"), byteArrayOf(4))
        assertEquals(null, repository.ensureCacheReady(source, recursive = true).getOrThrow())
        assertEquals(
            setOf("root.jpg", "child/child.jpg", "child/grandchild/deep.jpg", "child/new.jpg"),
            relativePaths(loadImages(recursive = true)),
        )
        assertEquals(setOf("root.jpg"), relativePaths(loadImages(recursive = false)))
    }

    @Test
    fun unfilteredListingPreservesShallowDirectoriesAndFlattensRecursiveFiles() = runBlocking {
        val shallow = repository.getItems(source, recursive = false).getOrThrow().map { it as NetworkFile }
        assertEquals(setOf("root.jpg", "child", "empty"), relativePaths(shallow))
        assertEquals(setOf("child", "empty"), relativePaths(shallow.filter { it.isDirectory }))

        val recursive = repository.getItems(source, recursive = true).getOrThrow().map { it as NetworkFile }
        assertEquals(
            setOf("root.jpg", "child/child.jpg", "child/grandchild/deep.jpg", "child/notes.txt"),
            relativePaths(recursive),
        )
        assertTrue(recursive.none { it.isDirectory })
    }

    @Test
    fun emptyFolderLoadsSuccessfullyInBothModes() = runBlocking {
        val emptySource = Local(name = "empty", path = root.resolve("empty").toString())
        for (recursive in listOf(false, true)) {
            assertEquals(emptyList(), repository.getItems(emptySource, recursive).getOrThrow())
        }
    }

    @Test
    fun desktopRefreshPreservesPhotosWhenALinkedDirectoryBecomesUnavailable() = runTest {
        val album = Files.createDirectory(root.resolve("album"))
        val link = album.resolve("photos")
        val target = root.resolve("child")
        val offline = root.resolve("offline")
        try {
            createDirectoryLink(link, target)
            val result = PlayViewModel(repository).getPagedImageFileInfo(
                Local(name = "linked", path = album.toString()), recursive = true, coroutineScope = backgroundScope,
            )
            val items = (result as UiState.Content).data
            val original = items.getRange(0, items.size)
            assertEquals(2, original.size)

            Files.move(target, offline)
            items.refreshSource()
            testScheduler.runCurrent()
            assertEquals(0, items.generation)
            assertEquals(original, items.getRange(0, items.size))

            Files.move(offline, target)
            Files.write(album.resolve("new.jpg"), byteArrayOf(1))
            items.refreshSource()
            testScheduler.runCurrent()
            assertEquals(listOf(album.resolve("new.jpg").toString()) + original, items.getRange(0, items.size))
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test
    fun directoryLinkToAncestorDoesNotLoopOrDuplicateFiles() = runBlocking {
        val link = root.resolve("child/back-to-root")
        try {
            createDirectoryLink(link, root)
            val files = withTimeout(5_000) { loadImages(recursive = true) }
            assertEquals(setOf("root.jpg", "child/child.jpg", "child/grandchild/deep.jpg"), relativePaths(files))
            assertEquals(3, files.size)
        } finally {
            // Remove the link itself before recursive fixture cleanup, especially for Windows junctions.
            Files.deleteIfExists(link)
        }
    }

    private fun createDirectoryLink(link: Path, target: Path) {
        if (System.getProperty("os.name").startsWith("Windows")) {
            val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true).start()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Creating a test junction timed out")
            assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
        } else {
            Files.createSymbolicLink(link, target)
        }
    }

    private suspend fun loadImages(recursive: Boolean): List<NetworkFile> =
        repository.getItems(source, recursive) {
            it is NetworkFile && !it.isDirectory && it.fileName.endsWith(".jpg")
        }.getOrThrow().map { it as NetworkFile }

    private fun relativePaths(files: List<NetworkFile>): Set<String> = files.map {
        root.relativize(Path.of(it.path)).toString().replace('\\', '/')
    }.toSet()
}
