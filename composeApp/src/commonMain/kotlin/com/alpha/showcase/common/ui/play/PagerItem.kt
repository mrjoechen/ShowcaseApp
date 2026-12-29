package com.alpha.showcase.common.ui.play

import LocalImageLoader
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import com.alpha.showcase.common.isImageDecodeFailure
import com.alpha.showcase.common.ui.ext.buildMediaImageRequest
import com.alpha.showcase.common.ui.ext.buildImageRequest
import com.alpha.showcase.common.ui.ext.getSimpleMessage
import com.alpha.showcase.common.ui.view.DataNotFoundAnim
import com.alpha.showcase.common.ui.view.LoadingIndicator
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.media_error_undecodable
import showcaseapp.composeapp.generated.resources.media_error_unsupported_type

/** Media pixels and load/playback events only. Information and actions belong to MediaOverlays. */
@Composable
fun PagerItem(
    state: MediaItemState,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    readMetadata: Boolean = true,
    onInteraction: (tap: Boolean) -> Unit = {},
    onImageDimensionsAvailable: (width: Int, height: Int) -> Unit = { _, _ -> },
    onComplete: (Any) -> Unit = {},
) {
    RetainMediaItemState(state)
    val data = state.data
    val unsupportedType = stringResource(Res.string.media_error_unsupported_type)
    val undecodable = stringResource(Res.string.media_error_undecodable)
    if (!data.isImage()) {
        // This KMP renderer has no video/Live Photo backend yet.
        Box(modifier) { DataNotFoundAnim(mediaLoadError(state, unsupportedType)) }
        return
    }
    val imageLoader = LocalImageLoader.current ?: coil3.SingletonImageLoader.get(LocalPlatformContext.current)
    val context = LocalPlatformContext.current
    val scope = rememberCoroutineScope()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val playing = rememberUpdatedState(active && LocalPlaybackActive.current && lifecycleState == Lifecycle.State.RESUMED)
    val transform = remember(scope) {
        { result: AsyncImagePainter.State ->
            val image = (result as? AsyncImagePainter.State.Success)?.result?.image
            if (result is AsyncImagePainter.State.Success && image is AnimatedMediaImage) {
                result.copy(painter = image.painter(scope) { playing.value })
            } else result
        }
    }
    val fit = state.contentScale == ContentScale.Fit
    // Only failed previews observe refreshes. A login can succeed even when listing fails.
    val session = (data as? DataWithType)?.immichSession
    var pendingRetry by remember(state) { mutableStateOf<ImmichImageFailure?>(null) }
    var retry by remember(state) { mutableIntStateOf(0) }
    val failure = pendingRetry
    if (session != null && failure != null) {
        LaunchedEffect(state, failure) {
            when (failure) {
                is ImmichImageFailure.Unauthorized -> session.login.first { it != null && it.revision > failure.revision }
                is ImmichImageFailure.MissingPreview -> session.albumRevision.first { it > failure.revision }
            }
            pendingRetry = null
            retry++
        }
    }
    val request = remember(context, state, readMetadata, fit, retry) {
        val base = if (readMetadata) buildMediaImageRequest(context, data) else buildImageRequest(context, data)
        if (fit) base.newBuilder().apply { prepareBlurSource() }.build() else base
    }
    Box(modifier.clipToBounds()) {
        if (fit) {
            state.displayedImage?.let { MediaBlurBackground(it, Modifier.matchParentSize()) }
        }
        key(retry) {
            AsyncImage(
                model = request,
                imageLoader = imageLoader,
                contentDescription = null,
                transform = transform,
                onState = {
                    when (it) {
                        is AsyncImagePainter.State.Success -> {
                            pendingRetry = null
                            state.loaded(it.result.image, it.result.mediaMetadata)
                            onImageDimensionsAvailable(it.result.image.width, it.result.image.height)
                            onComplete(data)
                        }
                        is AsyncImagePainter.State.Error -> {
                            pendingRetry = it.result.throwable as? ImmichImageFailure
                            state.failed(mediaLoadError(state, mediaLoadFailureMessage(it.result.throwable, undecodable)))
                            onComplete(data)
                        }
                        is AsyncImagePainter.State.Loading -> state.loading()
                        is AsyncImagePainter.State.Empty -> Unit
                    }
                },
                contentScale = state.contentScale,
                modifier = Modifier.fillMaxSize().mediaZoom(state, active) { onInteraction(true) },
            )
        }
        AnimatedVisibility(state.loading, enter = fadeIn(), exit = fadeOut()) { LoadingIndicator() }
        AnimatedVisibility(state.error != null, enter = fadeIn(), exit = fadeOut()) {
            DataNotFoundAnim(state.error.orEmpty())
        }
    }
}

/** Codec messages like "Failed to Image::makeFromEncoded" stay in Coil's log; users get the cause. */
internal fun mediaLoadFailureMessage(error: Throwable, undecodable: String): String =
    if (error.isImageDecodeFailure()) undecodable else error.getSimpleMessage()

/** Reuse sanitized display metadata instead of exposing authenticated source URLs. */
internal fun mediaLoadError(state: MediaItemState, message: String): String {
    val name = mediaMetadataRows(state).firstOrNull { it.kind == MediaMetadataKind.FileName }?.text
    return listOfNotNull(name, message).joinToString("\n")
}
