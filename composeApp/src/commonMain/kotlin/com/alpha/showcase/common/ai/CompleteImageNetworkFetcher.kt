@file:OptIn(coil3.annotation.ExperimentalCoilApi::class)

package com.alpha.showcase.common.ai

import coil3.network.*
import coil3.network.ktor3.asNetworkClient
import coil3.request.Options
import com.alpha.showcase.common.ui.ext.immichPlaybackSession
import com.alpha.showcase.common.ui.ext.immichPreview
import com.alpha.showcase.common.ui.play.ImmichImageFailure
import com.alpha.showcase.common.ui.play.ImmichPlaybackSession
import io.ktor.client.HttpClient
import okio.IOException

/** A range response is not a whole file even when an image decoder can display it. */
internal fun completeImageNetworkFetcherFactory() = NetworkFetcher.Factory(
    networkClient = {
        val delegate = HttpClient().asNetworkClient()
        object : NetworkClient {
            override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
                val session = request.extras[immichPlaybackSession]
                val sent = session?.login?.value
                suspend fun send(login: ImmichPlaybackSession.Login?): T {
                    val albumRevision = session?.albumRevision?.value
                    val current = if (login == null) request else request.copy(
                        headers = request.headers.newBuilder().apply { this["Authorization"] = login.bearer }.build()
                    )
                    return delegate.executeRequest(current) { response ->
                        if (response.isPartialImage) throw IOException("Incomplete HTTP image response")
                        if (response.code == 401 && login != null) throw ImmichImageFailure.Unauthorized(login.revision)
                        if (response.code == 404 && albumRevision != null) throw ImmichImageFailure.MissingPreview(albumRevision)
                        block(response)
                    }
                }
                try {
                    return send(sent)
                } catch (e: ImmichImageFailure.Unauthorized) {
                    // Retry once only if a newer login arrived while this request was in flight.
                    val latest = session?.login?.value ?: throw e
                    if (latest.revision == e.revision) throw e
                    return send(latest)
                }
            }
        }
    },
    cacheStrategy = { object : CacheStrategy {
        override suspend fun read(cacheResponse: NetworkResponse, networkRequest: NetworkRequest, options: Options): CacheStrategy.ReadResult =
            if (cacheResponse.isPartialImage || cacheResponse.isFailedPreview(networkRequest)) CacheStrategy.ReadResult(networkRequest)
            else CacheStrategy.DEFAULT.read(cacheResponse, networkRequest, options)

        override suspend fun write(cacheResponse: NetworkResponse?, networkRequest: NetworkRequest, networkResponse: NetworkResponse, options: Options): CacheStrategy.WriteResult =
            if (networkResponse.isFailedPreview(networkRequest)) CacheStrategy.WriteResult.DISABLED
            else CacheStrategy.DEFAULT.write(cacheResponse, networkRequest, networkResponse, options)
    } },
)

private val NetworkResponse.isPartialImage: Boolean get() = code == 206 || headers["Content-Range"] != null

// Immich can return 404 until a newly uploaded asset's preview is generated.
private fun NetworkResponse.isFailedPreview(request: NetworkRequest) =
    code >= 400 && request.extras[immichPreview] == true
