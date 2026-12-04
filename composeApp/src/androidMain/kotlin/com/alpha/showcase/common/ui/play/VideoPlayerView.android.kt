package com.alpha.showcase.common.ui.play

import AndroidApp
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import com.alpha.showcase.common.NetworkFileReader
import com.alpha.showcase.common.networkfile.model.NetworkFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.FileOutputStream

private const val MAX_VIDEO_CACHE_BYTES = 150L * 1024L * 1024L
private const val VIDEO_LOAD_TIMEOUT_MILLIS = 45_000L
private const val VIDEO_RETRY_DELAY_MILLIS = 800L
private const val MAX_VIDEO_RETRIES = 1

private sealed interface ResolvedVideoSource {
    data class LocalFile(val path: String) : ResolvedVideoSource
    data class RemoteUrl(val url: String, val headers: Map<String, String>) : ResolvedVideoSource
}

@Composable
internal actual fun PlatformVideoPlayer(
    data: Any,
    modifier: Modifier,
    contentScale: ContentScale,
    active: Boolean,
    muted: Boolean,
    minDurationMillis: Long,
    onLoadingChanged: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onCompleted: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val latestActive by rememberUpdatedState(active)
    val latestMuted by rememberUpdatedState(muted)
    val latestContentScale by rememberUpdatedState(contentScale)
    val latestMinDuration by rememberUpdatedState(minDurationMillis)
    val latestOnLoadingChanged by rememberUpdatedState(onLoadingChanged)
    val latestOnError by rememberUpdatedState(onError)
    val latestOnCompleted by rememberUpdatedState(onCompleted)

    var resolvedSource by remember(data) { mutableStateOf<ResolvedVideoSource?>(null) }
    var retryCount by remember(data) { mutableIntStateOf(0) }
    var hasPrepared by remember(data) { mutableStateOf(false) }
    var terminalError by remember(data) { mutableStateOf(false) }
    val controller = remember(data) { AndroidVideoController(coroutineScope) }

    fun handlePlaybackFailure(source: ResolvedVideoSource?, msg: String) {
        controller.release()
        if (source is ResolvedVideoSource.LocalFile) {
            deleteIfCachedVideo(source.path)
        }
        if (retryCount < MAX_VIDEO_RETRIES) {
            Log.w("ShowcaseVideo", "Playback error ($msg), scheduling retry #${retryCount + 1}")
            hasPrepared = false
            resolvedSource = null
            retryCount += 1
        } else {
            Log.e("ShowcaseVideo", "Playback failed permanently after $retryCount retries: $msg")
            terminalError = true
            latestOnLoadingChanged(false)
            latestOnError(msg)
        }
    }

    // Only resolve/prepare MediaPlayer when this page is active so off-screen pager items
    // (beyondViewportPageCount = 1) never compete for limited hardware OMX decoders.
    LaunchedEffect(data, active, retryCount) {
        if (!active) {
            controller.release()
            resolvedSource = null
            hasPrepared = false
            terminalError = false
            retryCount = 0
            latestOnLoadingChanged(false)
            return@LaunchedEffect
        }
        if (terminalError) return@LaunchedEffect
        resolvedSource = null
        hasPrepared = false
        latestOnLoadingChanged(true)
        if (retryCount > 0) {
            delay(VIDEO_RETRY_DELAY_MILLIS)
        }
        try {
            resolvedSource = resolveVideoSource(data, forceRefresh = retryCount > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("ShowcaseVideo", "Failed to resolve video source: ${e.message}", e)
            handlePlaybackFailure(null, e.message ?: "Failed to load video")
        }
    }

    // Watchdog so a stalled SMB transfer or hung MediaPlayer.prepareAsync() cannot freeze the slideshow.
    LaunchedEffect(data, active, retryCount, hasPrepared, terminalError) {
        if (active && !hasPrepared && !terminalError) {
            delay(VIDEO_LOAD_TIMEOUT_MILLIS)
            if (!hasPrepared && !terminalError) {
                Log.e("ShowcaseVideo", "Video load/prepare timed out after ${VIDEO_LOAD_TIMEOUT_MILLIS}ms")
                handlePlaybackFailure(resolvedSource, "Video load timeout")
            }
        }
    }

    LaunchedEffect(active, resolvedSource) {
        controller.setActive(active)
    }

    LaunchedEffect(contentScale) {
        controller.updateContentScale(contentScale)
    }

    LaunchedEffect(muted) {
        controller.setMuted(muted)
    }

    LaunchedEffect(minDurationMillis) {
        controller.updateMinDuration(minDurationMillis)
    }

    DisposableEffect(data) {
        onDispose {
            controller.release()
        }
    }

    val source = resolvedSource
    if (active && source != null && !terminalError) {
        androidx.compose.runtime.key(source, retryCount) {
            AndroidView(
                modifier = modifier,
                factory = { context ->
                    TextureView(context).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                controller.attach(
                                    textureView = this@apply,
                                    surfaceTexture = surfaceTexture,
                                    source = source,
                                    contentScale = latestContentScale,
                                    active = latestActive,
                                    muted = latestMuted,
                                    minDurationMillis = latestMinDuration,
                                    onPrepared = {
                                        hasPrepared = true
                                        latestOnLoadingChanged(false)
                                    },
                                    onError = { msg ->
                                        handlePlaybackFailure(source, msg)
                                    },
                                    onCompleted = { latestOnCompleted() },
                                )
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                controller.applyTransform()
                            }

                            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                                controller.release()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                        }
                    }
                },
                update = { textureView ->
                    controller.updateContentScale(contentScale)
                    controller.setMuted(muted)
                    controller.updateMinDuration(minDurationMillis)
                    if (textureView.isAvailable) {
                        controller.setActive(active)
                    }
                },
            )
        }
    }
}

private class AndroidVideoController(private val scope: CoroutineScope) {
    private var mediaPlayer: MediaPlayer? = null
    private var surface: Surface? = null
    private var textureView: TextureView? = null
    private var contentScale: ContentScale = ContentScale.Fit
    private var minDurationMillis: Long = 0L
    private var onCompletedCallback: (() -> Unit)? = null

    private var videoWidth: Int = 0
    private var videoHeight: Int = 0

    private var prepared: Boolean = false
    private var active: Boolean = false
    private var muted: Boolean = false
    private var completed: Boolean = false
    private var released: Boolean = false

    private var playSegmentStartTime: Long = 0L
    private var totalPlayTimeMillis: Long = 0L
    private var hasCompletedAtLeastOnce: Boolean = false
    private var intervalJob: Job? = null

    fun attach(
        textureView: TextureView,
        surfaceTexture: SurfaceTexture,
        source: ResolvedVideoSource,
        contentScale: ContentScale,
        active: Boolean,
        muted: Boolean,
        minDurationMillis: Long,
        onPrepared: () -> Unit,
        onError: (String) -> Unit,
        onCompleted: () -> Unit,
    ) {
        release()
        released = false
        this.textureView = textureView
        this.contentScale = contentScale
        this.active = active
        this.muted = muted
        this.minDurationMillis = minDurationMillis
        this.onCompletedCallback = onCompleted
        this.completed = false
        this.prepared = false
        this.playSegmentStartTime = 0L
        this.totalPlayTimeMillis = 0L
        this.hasCompletedAtLeastOnce = false

        val newSurface = Surface(surfaceTexture)
        this.surface = newSurface

        val mp = MediaPlayer()
        this.mediaPlayer = mp
        try {
            mp.setSurface(newSurface)
            when (source) {
                is ResolvedVideoSource.LocalFile -> {
                    val file = File(source.path)
                    if (!file.exists() || file.length() <= 0L) {
                        throw IllegalStateException("Video file missing or empty: ${file.name}")
                    }
                    mp.setDataSource(source.path)
                }
                is ResolvedVideoSource.RemoteUrl -> {
                    mp.setDataSource(AndroidApp, Uri.parse(source.url), source.headers)
                }
            }
            mp.setOnVideoSizeChangedListener { _, width, height ->
                videoWidth = width
                videoHeight = height
                applyTransform()
            }
            mp.setOnPreparedListener { player ->
                if (released) return@setOnPreparedListener
                prepared = true
                videoWidth = player.videoWidth
                videoHeight = player.videoHeight
                applyTransform()
                applyVolume()
                onPrepared()
                Log.i(
                    "ShowcaseVideo",
                    "Prepared video: ${videoWidth}x${videoHeight} active=${this.active} minDuration=${this.minDurationMillis}",
                )
                if (this.active) {
                    startPlayback()
                }
            }
            mp.setOnCompletionListener {
                if (released || completed) return@setOnCompletionListener
                val elapsed = currentElapsedPlayTime()
                Log.i(
                    "ShowcaseVideo",
                    "Video cycle completed: elapsed=${elapsed}ms minDuration=${this.minDurationMillis}ms active=${this.active}",
                )
                if (this.minDurationMillis > 0L && elapsed < this.minDurationMillis) {
                    // Shorter than slideshow interval -> loop/replay until interval completes
                    hasCompletedAtLeastOnce = true
                    runCatching {
                        mp.seekTo(0)
                        mp.start()
                    }
                    scheduleIntervalTimer()
                } else {
                    // Video has completed and met or exceeded minDurationMillis
                    completed = true
                    intervalJob?.cancel()
                    intervalJob = null
                    if (this.active) {
                        Log.i("ShowcaseVideo", "Video completed, advancing to next slide")
                        onCompletedCallback?.invoke()
                    }
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.e("ShowcaseVideo", "MediaPlayer error: what=$what extra=$extra")
                if (!released) {
                    onError("Video playback error ($what/$extra)")
                }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            release()
            onError(e.message ?: "Failed to prepare video")
        }
    }

    private fun currentElapsedPlayTime(): Long {
        val currentSegment = if (playSegmentStartTime > 0L) System.currentTimeMillis() - playSegmentStartTime else 0L
        return totalPlayTimeMillis + currentSegment
    }

    private fun startPlayback() {
        val mp = mediaPlayer ?: return
        if (released) return
        runCatching {
            if (!mp.isPlaying) mp.start()
            if (playSegmentStartTime == 0L) {
                playSegmentStartTime = System.currentTimeMillis()
            }
            scheduleIntervalTimer()
        }.onFailure { Log.e("ShowcaseVideo", "start() failed", it) }
    }

    private fun pausePlayback() {
        val mp = mediaPlayer ?: return
        if (released) return
        runCatching {
            if (mp.isPlaying) mp.pause()
        }
        if (playSegmentStartTime > 0L) {
            totalPlayTimeMillis += System.currentTimeMillis() - playSegmentStartTime
            playSegmentStartTime = 0L
        }
        intervalJob?.cancel()
        intervalJob = null
    }

    private fun scheduleIntervalTimer() {
        intervalJob?.cancel()
        if (minDurationMillis <= 0L || !active || released) return
        val elapsed = currentElapsedPlayTime()
        val remaining = minDurationMillis - elapsed
        intervalJob = scope.launch {
            if (remaining > 0L) {
                delay(remaining)
            }
            if (released || !active) return@launch
            if (hasCompletedAtLeastOnce) {
                Log.i("ShowcaseVideo", "Slideshow interval reached for looping video, advancing")
                completed = true
                onCompletedCallback?.invoke()
            }
        }
    }

    fun setActive(isActive: Boolean) {
        active = isActive
        val mp = mediaPlayer ?: return
        if (!prepared || released) return
        runCatching {
            if (isActive) {
                if (completed) {
                    completed = false
                    mp.seekTo(0)
                    playSegmentStartTime = 0L
                    totalPlayTimeMillis = 0L
                    hasCompletedAtLeastOnce = false
                }
                startPlayback()
            } else {
                pausePlayback()
            }
        }
    }

    fun updateMinDuration(duration: Long) {
        if (minDurationMillis != duration) {
            minDurationMillis = duration
            if (active && prepared && !completed) {
                scheduleIntervalTimer()
            }
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        applyVolume()
    }

    private fun applyVolume() {
        val mp = mediaPlayer ?: return
        if (released) return
        val volume = if (muted) 0f else 1f
        runCatching { mp.setVolume(volume, volume) }
    }

    fun updateContentScale(scale: ContentScale) {
        if (contentScale != scale) {
            contentScale = scale
            applyTransform()
        }
    }

    fun applyTransform() {
        val view = textureView ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        // On Android API 21+ (minSdk = 24), MediaPlayer/NuPlayer already applies MP4 rotation
        // metadata to the output SurfaceTexture (NATIVE_WINDOW_SET_BUFFERS_TRANSFORM) and reports
        // post-rotation display dimensions via getVideoWidth()/getVideoHeight().
        // Applying rotationDegrees again in TextureView's Matrix would double-rotate or swap axes.
        val viewAspect = vw / vh
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()

        val targetDisplayWidth: Float
        val targetDisplayHeight: Float

        if (contentScale == ContentScale.Crop) {
            if (videoAspect > viewAspect) {
                targetDisplayHeight = vh
                targetDisplayWidth = vh * videoAspect
            } else {
                targetDisplayWidth = vw
                targetDisplayHeight = vw / videoAspect
            }
        } else {
            if (videoAspect > viewAspect) {
                targetDisplayWidth = vw
                targetDisplayHeight = vw / videoAspect
            } else {
                targetDisplayHeight = vh
                targetDisplayWidth = vh * videoAspect
            }
        }

        val scaleX = targetDisplayWidth / vw
        val scaleY = targetDisplayHeight / vh

        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, vw / 2f, vh / 2f)
        view.setTransform(matrix)
        Log.d(
            "ShowcaseVideo",
            "applyTransform: view=${vw.toInt()}x${vh.toInt()} video=${videoWidth}x${videoHeight} scale=$contentScale sx=$scaleX sy=$scaleY",
        )
    }

    fun release() {
        released = true
        prepared = false
        intervalJob?.cancel()
        intervalJob = null
        playSegmentStartTime = 0L
        totalPlayTimeMillis = 0L
        hasCompletedAtLeastOnce = false
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching { mp.setSurface(null) }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        val s = surface
        surface = null
        if (s != null) {
            runCatching { s.release() }
        }
        textureView = null
    }
}

private fun videoCacheDir(): File {
    val baseDir = AndroidApp.externalCacheDir ?: AndroidApp.cacheDir
    return File(baseDir, "video_cache")
}

private fun deleteIfCachedVideo(path: String) {
    runCatching {
        val cacheCanonical = videoCacheDir().canonicalPath
        val file = File(path)
        if (file.canonicalPath.startsWith(cacheCanonical) && file.exists()) {
            Log.w("ShowcaseVideo", "Deleting potentially corrupted cached video: ${file.name}")
            file.delete()
        }
    }
}

private suspend fun resolveVideoSource(raw: Any, forceRefresh: Boolean = false): ResolvedVideoSource = withContext(Dispatchers.IO) {
    val data = if (raw is DataWithType) raw.data else raw
    when (data) {
        is NetworkFile -> {
            val scheme = data.path.substringBefore("://").lowercase()
            if (scheme in setOf("smb", "ftp", "sftp")) {
                val cached = cacheNetworkVideo(data, forceRefresh = forceRefresh)
                ResolvedVideoSource.LocalFile(cached.absolutePath)
            } else if (scheme == "http" || scheme == "https") {
                ResolvedVideoSource.RemoteUrl(data.path, emptyMap())
            } else {
                ResolvedVideoSource.LocalFile(data.path)
            }
        }
        is UrlWithAuth -> {
            val headers = mapOf(data.key to data.value)
            ResolvedVideoSource.RemoteUrl(data.url, headers)
        }
        is String -> {
            val lower = data.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                ResolvedVideoSource.RemoteUrl(data, emptyMap())
            } else {
                ResolvedVideoSource.LocalFile(data)
            }
        }
        else -> throw IllegalArgumentException("Unsupported video source: ${data::class.simpleName}")
    }
}

private suspend fun cacheNetworkVideo(file: NetworkFile, forceRefresh: Boolean = false): File {
    val cacheDir = videoCacheDir().apply { mkdirs() }
    val ext = file.fileName.substringAfterLast('.', "mp4").lowercase().take(8)
    val key = "${file.remote.name}|${file.path}|${file.size}|${file.modTime}".encodeUtf8().sha256().hex()
    val target = File(cacheDir, "$key.$ext")
    if (forceRefresh && target.exists()) {
        runCatching { target.delete() }
    }
    if (!forceRefresh && target.exists() && target.length() > 0L && (file.size <= 0L || target.length() == file.size)) {
        target.setLastModified(System.currentTimeMillis())
        return target
    }

    val tmp = File(cacheDir, "$key.$ext.tmp")
    try {
        NetworkFileReader.getInstance().readFile(file).getOrThrow().use { input ->
            FileOutputStream(tmp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
        currentCoroutineContext().ensureActive()
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        pruneVideoCache(cacheDir, keep = target)
        return target
    } catch (e: Throwable) {
        runCatching { tmp.delete() }
        throw e
    }
}

private fun pruneVideoCache(cacheDir: File, keep: File) {
    val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
    var total = files.sumOf { it.length() }
    if (total <= MAX_VIDEO_CACHE_BYTES) return
    for (file in files.sortedBy { it.lastModified() }) {
        if (total <= MAX_VIDEO_CACHE_BYTES) break
        if (file.absolutePath == keep.absolutePath) continue
        val len = file.length()
        if (file.delete()) {
            total -= len
        }
    }
}
