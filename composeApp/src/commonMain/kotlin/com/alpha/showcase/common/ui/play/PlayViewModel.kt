package com.alpha.showcase.common.ui.play

import com.alpha.showcase.common.cache.CacheSyncResult
import com.alpha.showcase.common.cache.MediaDiff
import com.alpha.showcase.common.mtphoto.MTPhotoFile
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Ftp
import com.alpha.showcase.common.networkfile.storage.remote.GitHubSource
import com.alpha.showcase.common.networkfile.storage.remote.ImmichSource
import com.alpha.showcase.common.networkfile.storage.remote.Local
import com.alpha.showcase.common.networkfile.storage.remote.RcloneRemoteApi
import com.alpha.showcase.common.networkfile.storage.remote.RemoteApi
import com.alpha.showcase.common.networkfile.storage.remote.RemoteStorage
import com.alpha.showcase.common.networkfile.storage.remote.RssSource
import com.alpha.showcase.common.networkfile.storage.remote.S3Source
import com.alpha.showcase.common.networkfile.storage.remote.PexelsSource
import com.alpha.showcase.common.networkfile.storage.remote.Sftp
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.networkfile.storage.remote.TMDBSource
import com.alpha.showcase.common.networkfile.storage.remote.UnSplashSource
import com.alpha.showcase.common.networkfile.storage.remote.WebDav
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.repo.CachedSourceInfo
import com.alpha.showcase.common.repo.RepoManager
import com.alpha.showcase.common.repo.S3_OBJECT_KEY
import com.alpha.showcase.common.repo.S3ObjectUrlSigner
import com.alpha.showcase.common.repo.SourceListRepo
import com.alpha.showcase.common.repo.createS3ObjectUrlSigner
import com.alpha.showcase.common.repo.webDavOrigin
import com.alpha.showcase.common.ui.ext.getSimpleMessage
import com.alpha.showcase.common.ui.settings.SortRule
import com.alpha.showcase.common.ui.vm.UiState
import com.alpha.showcase.common.utils.Log
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.core.toByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

/** Keep surviving items in their relative random order when the list grows or shrinks. */
private fun List<Any>.shuffledForSession(seed: Long): List<Any> =
    map { item -> Random(seed xor stableMediaKey(item).hashCode().toLong()).nextLong() to item }
        .sortedWith(compareBy<Pair<Long, Any>> { it.first }.thenBy { stableMediaKey(it.second).toString() })
        .map { it.second }

internal suspend fun convertNetworkFilesForPlayback(
    api: RemoteApi,
    files: List<NetworkFile>,
    signingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    resolveS3Signer: suspend (S3Source) -> S3ObjectUrlSigner = { createS3ObjectUrlSigner(it) },
): List<Any> = when (api) {
    is WebDav -> if (files.isEmpty()) {
        emptyList()
    } else {
        val origin = webDavOrigin(api.url)
        val auth = "Basic ${Base64.encode("${api.user}:${RConfig.decryptAsync(api.passwd)}".toByteArray())}"
        files.map { networkFile ->
            UrlWithAuth(
                url = origin + "/" + networkFile.path.removePrefix("/"),
                key = HttpHeaders.Authorization,
                value = auth,
                cacheKey = com.alpha.showcase.common.networkImageCacheKey(networkFile),
                origin = PlaybackFileOrigin(api.name, api.schema.trimEnd(':', '/'), networkFile.fileName),
            )
        }
    }
    is S3Source -> if (files.isEmpty()) {
        emptyList()
    } else {
        when (val resolution = withContext(signingDispatcher) {
            try {
                val signer = resolveS3Signer(api)
                val items = ArrayList<Any>(files.size)
                files.forEachIndexed { index, file ->
                    if (index > 0) yield()
                    ensureActive()
                    val objectKey = file.extra?.get(S3_OBJECT_KEY) ?: file.path
                    val cacheKey = s3NetworkFileCacheKey(file)
                    val initialSignedRequest = signer.sign(objectKey)
                    items += DataWithType(
                        data = ResolvedImageModel(
                            initialSignedRequest = initialSignedRequest,
                            stableKey = file.path,
                            cacheKey = cacheKey,
                            refreshSignedRequest = { signer.sign(objectKey) },
                        ),
                        type = file.mimeType,
                    )
                }
                S3PlaybackResolution.Success(items)
            } catch (e: Exception) {
                S3PlaybackResolution.Failure(e)
            }
        }) {
            is S3PlaybackResolution.Success -> resolution.items
            is S3PlaybackResolution.Failure -> throw resolution.exception
        }
    }
    is RssSource -> files.map { it.path }
    else -> files.map { it as Any }
}

private sealed interface S3PlaybackResolution {
    data class Success(val items: List<Any>) : S3PlaybackResolution
    data class Failure(val exception: Exception) : S3PlaybackResolution
}

/**
 * Cache-DB path candidates for a converted playback item. Resolved request data
 * is deliberately ignored: signed URLs expire, while [ResolvedImageModel.stableKey]
 * retains the durable source identity used by paging anchors and cache lookup.
 */
internal fun cachePathCandidates(api: RemoteApi, item: Any): List<String> {
    return when {
        api is WebDav && item is UrlWithAuth -> {
            val base = webDavOrigin(api.url)
            val stripped = item.url.removePrefix(base)
            listOf(stripped, stripped.removePrefix("/")).distinct()
        }
        item is String -> listOf(item)
        item is UrlWithAuth -> listOf(item.url)
        item is ResolvedImageModel -> cachePathCandidates(api, item.stableKey)
        item is DataWithType -> cachePathCandidates(api, item.data)
        item is NetworkFile -> listOf(item.path)
        else -> emptyList()
    }
}

internal suspend fun <T> playbackUiStateBoundary(
    block: suspend () -> UiState<T>,
): UiState<T> = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    UiState.Error(e.getSimpleMessage())
}

private val playbackNameComparator = Comparator<Any> { left, right ->
    val leftMTPhoto = left.mtPhotoFileOrNull()
    val rightMTPhoto = right.mtPhotoFileOrNull()
    if (leftMTPhoto != null && rightMTPhoto != null) {
        val nameComparison = leftMTPhoto.fileName.compareTo(
            rightMTPhoto.fileName,
            ignoreCase = true,
        )
        if (nameComparison != 0) nameComparison else leftMTPhoto.fileId.compareTo(rightMTPhoto.fileId)
    } else {
        playbackNameKey(left).compareTo(playbackNameKey(right))
    }
}

private val playbackDateComparator = Comparator<Any> { left, right ->
    val leftMTPhoto = left.mtPhotoFileOrNull()
    val rightMTPhoto = right.mtPhotoFileOrNull()
    if (leftMTPhoto != null && rightMTPhoto != null) {
        val dateComparison = leftMTPhoto.tokenAt.compareTo(rightMTPhoto.tokenAt)
        if (dateComparison != 0) dateComparison else leftMTPhoto.fileId.compareTo(rightMTPhoto.fileId)
    } else {
        playbackDateKey(left).compareTo(playbackDateKey(right))
    }
}

private fun Any.mtPhotoFileOrNull(): MTPhotoFile? =
    (this as? DataWithType)?.data as? MTPhotoFile

private fun playbackNameKey(item: Any): String = when (item) {
    is NetworkFile -> item.fileName
    is String -> item
    is DataWithType -> item.data.toString()
    else -> ""
}

private fun playbackDateKey(item: Any): String = when (item) {
    is NetworkFile -> item.modTime
    is String -> item
    is DataWithType -> item.data.toString()
    else -> ""
}

open class PlayViewModel(repo: RepoManager? = null) {

    companion object : PlayViewModel()

    private val sourceRepo by lazy {
        repo ?: RepoManager()
    }

    private val sourceListRepo by lazy {
        SourceListRepo()
    }

    suspend fun getImageFileInfo(
        api: RemoteApi,
        recursive: Boolean = false,
        supportVideo: Boolean = false,
        sortRule: Int = -1,
        shuffleSeed: Long = Random.nextLong(),
    ): UiState<List<Any>> = loadImageFileInfo(api, recursive, supportVideo, sortRule, shuffleSeed)

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun loadImageFileInfo(
        api: RemoteApi,
        recursive: Boolean,
        supportVideo: Boolean,
        sortRule: Int,
        shuffleSeed: Long,
        refreshing: Boolean = false,
        immichSession: ImmichPlaybackSession? = null,
    ): UiState<List<Any>> = playbackUiStateBoundary {

        var imageFiles = withContext(Dispatchers.Default) {
            sourceRepo.getPlaybackItems(api, recursive, refreshing, immichSession) {
                it.isImage() || (supportVideo && it.isVideo())
            }
        }
        if (imageFiles.isSuccess && imageFiles.getOrDefault(emptyList())
                .isNotEmpty() && sortRule != -1
        ) {

            imageFiles = withContext(Dispatchers.Default) {

                val list = imageFiles.getOrDefault(emptyList())
                val sorted = when (sortRule) {


                    SortRule.Random.value -> {
                        list.shuffledForSession(shuffleSeed)
                    }

                    SortRule.NameAsc.value -> {
                        list.sortedWith(playbackNameComparator)
                    }

                    SortRule.NameDesc.value -> {
                        list.sortedWith(playbackNameComparator.reversed())
                    }

                    SortRule.DateAsc.value -> {
                        list.sortedWith(playbackDateComparator)
                    }

                    SortRule.DateDesc.value -> {
                        list.sortedWith(playbackDateComparator.reversed())
                    }

                    else -> {
                        list
                    }

                }

                Result.success(sorted)

            }

        }


        if (imageFiles.isSuccess) {
//      UiState.Content(imageFiles.data !!)
            when (api) {
                is Local -> {

                    val imagePathStrings = imageFiles.getOrNull()?.map {
                        (it as NetworkFile).path
                    }
                    UiState.Content(imagePathStrings ?: emptyList())
                }

                is RcloneRemoteApi -> {

                    if (api is WebDav) {
                        val list = convertNetworkFilesForPlayback(api, imageFiles.getOrNull().orEmpty().map { it as NetworkFile })
                        if (list.isNotEmpty()) {
                            UiState.Content(list)
                        } else {
                            UiState.Error("No content found!")
                        }
                    } else if (api is Smb || api is Ftp || api is Sftp) {
                        if (imageFiles.isSuccess) {
                            UiState.Content(imageFiles.getOrNull() ?: emptyList())
                        } else {
                            UiState.Error(imageFiles.exceptionOrNull()?.message ?: "Error")
                        }
                    }else{
                        UiState.Error("Error !")
                    }

                }

                is GitHubSource -> {
                    // add Auth token
                    val token = RConfig.decryptAsync(api.token)
                    if (token.isBlank()) {
                        UiState.Content(imageFiles.getOrNull()!!)
                    } else {
                        val list = mutableListOf<UrlWithAuth>()
                        imageFiles.getOrNull()?.forEach {
                            list.add(
                                UrlWithAuth(
                                    it as String,
                                    HttpHeaders.Authorization,
                                    "token $token"
                                )
                            )
                        }

                        UiState.Content(list)
                    }
                }

                is S3Source -> {
                    val networkFiles = imageFiles.getOrNull().orEmpty().map { it as NetworkFile }
                    UiState.Content(convertNetworkFilesForPlayback(api, networkFiles))
                }

                is RssSource -> {
                    val networkFiles = imageFiles.getOrNull().orEmpty().map { it as NetworkFile }
                    UiState.Content(convertNetworkFilesForPlayback(api, networkFiles))
                }

                else -> {
                    UiState.Content(imageFiles.getOrNull()!!)
                }
            }

        } else {
            UiState.Error(imageFiles.exceptionOrNull()?.getSimpleMessage()?: "Error")
        }
    }

    /**
     * Paged version of getImageFileInfo for cached sources.
     * Returns a PagingPlayItems that loads data in pages from the database.
     * Falls back to full loading for non-cached sources.
     *
     * For cached sources with displayable data, returns immediately (including a
     * partial first-sync snapshot). When background sync completes, the returned
     * PagingPlayItems is refreshed in-place — no object replacement. If no media
     * is displayable yet, this call remains suspended while the UI stays Loading
     * and returns the single post-sync result.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun getPagedImageFileInfo(
        api: RemoteApi,
        recursive: Boolean = false,
        supportVideo: Boolean = false,
        sortRule: Int = -1,
        coroutineScope: CoroutineScope,
        forceRefresh: Boolean = false,
    ): UiState<PagingPlayItems> = playbackUiStateBoundary {
        withContext(Dispatchers.Default) {
            val cacheResult = sourceRepo.ensureCacheReady(api, recursive, supportVideo, forceRefresh)
            val cachedInfo = cacheResult.getOrNull()

            if (cachedInfo != null) {
                val session = PagedSourceSession(cachedInfo)
                val shuffleSeed = Random.nextLong()
                val result = buildPagedResult(
                    api = api,
                    recursive = recursive,
                    session = session,
                    supportVideo = supportVideo,
                    sortRule = sortRule,
                    coroutineScope = coroutineScope,
                    shuffleSeed = shuffleSeed,
                )

                if (result is UiState.Content) {
                    return@withContext result
                }

                // No data yet. ALWAYS await recovery on this request's own suspend
                // result instead of returning Loading plus a process-global event:
                // the sync may still be running (slow first sync), may have JUST finished between
                // buildPagedResult and here (a fast re-sync of a stale-empty cache —
                // checking a transient isCompleted flag would skip recovery and freeze
                // an Error built against the PRE-sync rows), or never needed to run
                // (genuinely fresh empty cache). The observer awaits the completion —
                // instantly when it is already terminal, including AlreadyFresh —
                // re-resolves the committed version and returns the rebuilt result, so
                // every interleaving converges on the post-sync truth.
                return@withContext awaitSlowSyncRecovery(
                    api = api,
                    recursive = recursive,
                    cachedInfo = cachedInfo,
                    supportVideo = supportVideo,
                    sortRule = sortRule,
                    coroutineScope = coroutineScope,
                )
            }

            // ensureCacheReady FAILED for a cacheable source (sync error / empty after
            // timeout). Surface the error instead of falling through to a second full
            // network traversal. Only a successful null (= source isn't cache-backed)
            // should use the legacy full-load path below.
            if (cacheResult.isFailure) {
                return@withContext UiState.Error(
                    cacheResult.exceptionOrNull()?.getSimpleMessage() ?: "No content found!"
                )
            }

            val seed = Random.nextLong()
            val session = if (api is ImmichSource) ImmichPlaybackSession() else null
            suspend fun readSource(refreshing: Boolean) =
                loadImageFileInfo(api, recursive, supportVideo, sortRule, seed, refreshing, session)

            val fullResult = readSource(refreshing = forceRefresh)
            return@withContext when (fullResult) {
                is UiState.Content -> {
                    if (fullResult.data.isEmpty()) {
                        UiState.Error("No content found!")
                    } else {
                        val items = PagingPlayItems.fromList(fullResult.data, coroutineScope)
                        // One session owns both the scan (including token rotation) and publication.
                        val updates = Mutex()
                        items.refreshSource = {
                            updates.withLock {
                                // Non-cache sources already load a complete list. Compare it
                                // in memory, retaining existing objects for unchanged entries.
                                val old = items.loadedPages()[0].orEmpty()
                                val prepared = withContext(Dispatchers.Default) {
                                    val result = readSource(refreshing = true)
                                    val fresh = (result as? UiState.Content)?.data
                                    if (fresh == null || fresh == old) null else {
                                        val existing = old.associateBy(::stableMediaKey)
                                        val updated = fresh.map { item ->
                                            existing[stableMediaKey(item)]?.takeIf { it == item } ?: item
                                        }
                                        PreparedPagingRefresh(
                                            totalCount = updated.size,
                                            firstPage = updated,
                                            commitCandidatePin = { true },
                                            locateSuccessor = listSuccessors(old, updated),
                                        )
                                    }
                                }
                                if (prepared != null) items.publishSourceRefresh { prepared }
                            }
                        }
                        UiState.Content(items)
                    }
                }
                is UiState.Error -> UiState.Error(fullResult.msg ?: "Error")
                UiState.Loading -> UiState.Loading
            }
        }
    }

    private fun observeSyncCompletion(
        cachedInfo: CachedSourceInfo,
        coroutineScope: CoroutineScope,
        reconcile: suspend () -> Unit,
    ) {
        coroutineScope.launchBoundedRecoveryObserver(
            awaitEvent = { cachedInfo.syncCompletion.await() },
            reconcile = { result ->
                // A failed first sync can still have committed a playable partial result.
                if (result !is CacheSyncResult.AlreadyFresh) reconcile()
            },
            onAttemptFailure = { stage, attempt, failure ->
                Log.e(
                    "PlayViewModel",
                    recoveryFailureLogMessage(stage, attempt, failure),
                )
            },
            onExhausted = { failure ->
                Log.e(
                    "PlayViewModel",
                    recoveryFailureLogMessage(
                        RecoveryObserverStage.Exhausted,
                        null,
                        failure,
                    ),
                )
            },
        )
    }

    /**
     * For the slow-first-sync case, keep this request suspended while the caller's
     * UI remains Loading. Completion and the rebuilt state are delivered through
     * the same coroutine, so a fast recovery cannot be overwritten by a later
     * Loading assignment and separate PlayPages cannot consume each other's state.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun awaitSlowSyncRecovery(
        api: RemoteApi,
        recursive: Boolean,
        cachedInfo: CachedSourceInfo,
        supportVideo: Boolean,
        sortRule: Int,
        coroutineScope: CoroutineScope,
    ): UiState<PagingPlayItems> = try {
        awaitRecoveredUiState(
            awaitCompletion = { cachedInfo.syncCompletion.await() },
            rebuild = {
                // The sync that we were waiting on has now finished. Re-resolve the
                // committed version (the pending-time cachedInfo predates it), build
                // the final result from the DB and return it. No further
                // observeSyncCompletion is needed — this sync is the terminal event
                // for this source key.
                val newVersion = sourceRepo.resolveCommittedSyncVersion(cachedInfo)
                val session = PagedSourceSession(
                    cachedInfo.copy(committedSyncVersion = newVersion, initialSnapshot = false)
                )
                val recovered = buildPagedResult(
                    api = api,
                    recursive = recursive,
                    session = session,
                    supportVideo = supportVideo,
                    sortRule = sortRule,
                    coroutineScope = coroutineScope,
                    shuffleSeed = Random.nextLong(),
                    observeInitialSync = false,
                )
                when (recovered) {
                    is UiState.Content -> recovered
                    // Sync finished with still no data — surface an empty/error state.
                    else -> UiState.Error("No content found!")
                }
            },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        UiState.Error(e.getSimpleMessage())
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun buildPagedResult(
        api: RemoteApi,
        recursive: Boolean,
        session: PagedSourceSession,
        supportVideo: Boolean,
        sortRule: Int,
        coroutineScope: CoroutineScope,
        shuffleSeed: Long,
        observeInitialSync: Boolean = true,
    ): UiState<PagingPlayItems> {
        val cachedInfo = session.info
        // Freeze the first scan at a row boundary before sorting. Later batches can
        // then join the same shuffle without shifting windows we are still reading.
        val snapshotMaxId = if (cachedInfo.initialSnapshot && sortRule == SortRule.Random.value) {
            sourceRepo.snapshotMaxId(cachedInfo)
        } else null
        val totalCount = sourceRepo.countMedia(cachedInfo, supportVideo, snapshotMaxId)
        if (totalCount == 0) {
            return UiState.Error("No content found!")
        }

        // Sort the entire pinned version before paging. Use that same order for
        // every lookup, including the old and new sides of a refresh.
        val order = PagedMediaOrder(supportVideo, sortRule, shuffleSeed, snapshotMaxId)
        val firstPage = loadConvertedMediaPage(
            api = api,
            info = cachedInfo,
            order = order,
            offset = 0,
            limit = PagingPlayItems.DEFAULT_PAGE_SIZE,
        )

        if (firstPage.isEmpty()) {
            return UiState.Error("No content found!")
        }

        val pagingItems = PagingPlayItems(
            totalCount = totalCount,
            initialPage = firstPage,
            coroutineScope = coroutineScope,
            loadPage = { offset, limit ->
                loadPinnedPageOrStageRecovery(
                    session = session,
                    loadPinned = { pinned ->
                        loadConvertedMediaPage(
                            api = api,
                            info = pinned,
                            order = order,
                            offset = offset,
                            limit = limit,
                        )
                    },
                    resolveLiveVersion = { pinned ->
                        sourceRepo.resolveCommittedSyncVersion(pinned)
                    },
                )
            },
            locateIndex = { item ->
                val info = session.info
                var located: Int? = null
                for (candidate in cachePathCandidates(api, item)) {
                    located = order.locate(info, candidate)
                    if (located != null) break
                }
                located
            },
        )
        // The initial sync observer, timer and expired-page recovery all change
        // the same pin. Keep ownership until the reducer has installed the new pages.
        val updates = Mutex()
        suspend fun reconcileCommittedMedia() = withContext(Dispatchers.Default) {
            val current = session.info
            // An absent commit is not a successful scan of an empty directory.
            val newVersion = sourceRepo.resolveCommittedSyncVersion(current) ?: return@withContext
            val sameVersion = newVersion == current.committedSyncVersion
            if (sameVersion && !current.initialSnapshot) return@withContext
            val candidate = current.copy(committedSyncVersion = newVersion, initialSnapshot = false)
            val count = sourceRepo.countMedia(candidate, supportVideo)
            val oldCount = pagingItems.totalCount
            if (sameVersion && count == oldCount && snapshotMaxId != null) {
                session.commitCandidate(current, candidate)
                return@withContext
            }

            // Unbounded first snapshots use insertion order until the scan completes.
            val diff = if (!sameVersion && !current.initialSnapshot && current.committedSyncVersion != null) {
                sourceRepo.mediaDiff(current, newVersion, supportVideo).takeIf {
                    // A much older generation may have fallen out of grace retention.
                    oldCount + it.added.size - it.removed.size == count
                }
            } else null
            currentCoroutineContext().ensureActive()
            if (diff?.isEmpty == true) {
                // The new version has identical media. Move the database pin silently
                // before the next sync purges the previous copy.
                session.commitCandidate(current, candidate)
                return@withContext
            }

            val removed = diff?.removed.orEmpty()
            pagingItems.publishSourceRefresh(claimIf = { session.info === current }) {
                prepareCandidateRefresh(
                    candidate = candidate,
                    api = api,
                    order = order,
                    commitCandidatePin = { session.commitCandidate(current, candidate) },
                    diff = diff,
                    loaded = pagingItems.loadedPages(),
                    locateSuccessor = if (removed.isEmpty()) null else { item ->
                        order.locateSuccessor(current, candidate, oldCount, removed, item)
                    },
                )
            }
        }
        if (observeInitialSync) {
            observeSyncCompletion(cachedInfo, coroutineScope) {
                updates.withLock { reconcileCommittedMedia() }
            }
        }
        pagingItems.refreshSource = {
            // Join the cache's in-flight scan without blocking recovery of a purged page.
            val refreshed = withContext(Dispatchers.Default) {
                sourceRepo.ensureCacheReady(api, recursive, supportVideo, forceRefresh = true).getOrThrow()
            }
            if (refreshed != null) {
                refreshed.syncCompletion.await()
                // A superseded scan can fail while another writer successfully commits.
                updates.withLock { reconcileCommittedMedia() }
            }
        }
        session.onPinLost = { recovery ->
            coroutineScope.launch {
                try {
                    updates.withLock {
                        pagingItems.publishSourceRefresh(claimIf = { session.isCurrent(recovery) }) {
                            prepareCandidateRefresh(
                                candidate = recovery.candidate,
                                api = api,
                                order = order,
                                commitCandidatePin = { session.commitRecovery(recovery) },
                            )
                        }
                    }
                } finally {
                    session.abandonRecovery(recovery)
                }
            }
        }
        return UiState.Content(pagingItems)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun prepareCandidateRefresh(
        candidate: CachedSourceInfo,
        api: RemoteApi,
        order: PagedMediaOrder,
        commitCandidatePin: () -> Boolean,
        diff: MediaDiff? = null,
        loaded: Map<Int, List<Any>> = emptyMap(),
        locateSuccessor: (suspend (Any) -> Int?)? = null,
    ): PreparedPagingRefresh? = withContext(Dispatchers.Default) {
        val count = sourceRepo.countMedia(candidate, order.supportVideo)
        if (count == 0) return@withContext PreparedPagingRefresh(0, emptyList(), commitCandidatePin)

        // Only the bounded resident window is materialized. Reuse unchanged models
        // across page boundaries, including authenticated WebDAV and signed S3 data.
        val reusable = mutableMapOf<String, Any>()
        if (diff != null) {
            for (page in loaded.values) for (item in page) {
                for (path in cachePathCandidates(api, item)) {
                    if (path !in diff.modified && path !in diff.removed && path !in diff.added) {
                        reusable[path] = item
                    }
                }
            }
        }
        val pageSize = PagingPlayItems.DEFAULT_PAGE_SIZE
        val updated = mutableMapOf<Int, List<Any>>()
        for (number in loaded.keys + 0) {
            val offset = number * pageSize
            if (offset >= count) continue
            val page = loadConvertedMediaPage(
                api = api,
                info = candidate,
                order = order,
                offset = offset,
                limit = pageSize,
                reusable = reusable,
            )
            if (page.size != minOf(pageSize, count - offset)) return@withContext null
            updated[number] = page
        }
        PreparedPagingRefresh(
            totalCount = count,
            firstPage = checkNotNull(updated.remove(0)),
            commitCandidatePin = commitCandidatePin,
            additionalPages = updated,
            locateSuccessor = locateSuccessor,
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun loadConvertedMediaPage(
        api: RemoteApi,
        info: CachedSourceInfo,
        order: PagedMediaOrder,
        offset: Int,
        limit: Int,
        reusable: Map<String, Any> = emptyMap(),
    ): List<Any> {
        val rawPage = order.page(info, offset, limit)
        return if (reusable.isEmpty()) {
            convertNetworkFiles(api, rawPage)
        } else {
            val missing = rawPage.filterNot { it.path in reusable }
            val fresh = convertNetworkFiles(api, missing).iterator()
            rawPage.map { reusable[it.path] ?: fresh.next() }
        }
    }

    private inner class PagedMediaOrder(
        val supportVideo: Boolean,
        private val sortRule: Int,
        seed: Long,
        private val snapshotMaxId: Long?,
    ) {
        private val shuffleSeed = seed.takeIf { sortRule == SortRule.Random.value }

        suspend fun page(info: CachedSourceInfo, offset: Int, limit: Int) =
            sourceRepo.loadMediaPage(info, supportVideo, sortRule, offset, limit, shuffleSeed, snapshotMaxId)

        suspend fun locate(info: CachedSourceInfo, path: String) =
            sourceRepo.locateMediaIndex(info, supportVideo, sortRule, path, shuffleSeed, snapshotMaxId)

        // The cache retains the previous committed version. Walk it only when the
        // visible item disappeared, then locate the survivor under the new sort.
        suspend fun locateSuccessor(
            previous: CachedSourceInfo,
            current: CachedSourceInfo,
            previousCount: Int,
            removed: Set<String>,
            item: Any,
        ): Int? = withContext(Dispatchers.Default) {
            val path = cachePathCandidates(previous.remoteApi, item).firstOrNull { it in removed }
                ?: return@withContext null
            if (removed.size == previousCount) return@withContext 0
            val index = locate(previous, path) ?: return@withContext null
            var offset = (index + 1) % previousCount
            // Including the removed anchor, at most removed.size steps are needed.
            var remaining = removed.size
            while (remaining > 0) {
                val limit = minOf(remaining, previousCount - offset, PagingPlayItems.DEFAULT_PAGE_SIZE)
                val rows = page(previous, offset, limit)
                if (rows.isEmpty()) break
                val survivor = rows.firstOrNull { it.path !in removed }
                if (survivor != null) return@withContext locate(current, survivor.path)
                remaining -= rows.size
                offset = (offset + rows.size) % previousCount
            }
            null
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    internal suspend fun convertNetworkFiles(api: RemoteApi, files: List<NetworkFile>): List<Any> {
        return when (api) {
            is Local -> files.map { it.path }
            is WebDav -> convertNetworkFilesForPlayback(api, files)
            is GitHubSource -> {
                val token = RConfig.decryptAsync(api.token)
                if (token.isBlank()) {
                    files.map { it as Any }
                } else {
                    files.map { UrlWithAuth(it.path, HttpHeaders.Authorization, "token $token") }
                }
            }
            is UnSplashSource -> files.map { file ->
                DataWithType(file.path, file.mimeType.removePrefix("image/").ifBlank { "jpg" })
            }
            is PexelsSource -> files.map { it.path }
            is TMDBSource -> files.map { it.path }
            is S3Source -> convertNetworkFilesForPlayback(api, files)
            is RssSource -> convertNetworkFilesForPlayback(api, files)
            else -> files.map { it as Any }
        }
    }

    suspend fun getFileInfo(remoteStorage: RemoteStorage): UiState<Any> {
        val fileInfo = sourceRepo.getItem(remoteStorage)
        return if (fileInfo.isSuccess) {
            UiState.Content(fileInfo.getOrNull()!!)
        } else {
            UiState.Error(fileInfo.toString())
        }
    }

}
