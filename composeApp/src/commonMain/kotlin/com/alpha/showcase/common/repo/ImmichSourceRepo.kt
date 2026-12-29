package com.alpha.showcase.common.repo

import com.alpha.showcase.api.immich.ImmichApi
import com.alpha.showcase.api.immich.LoginRequest
import com.alpha.showcase.common.networkfile.storage.remote.IMMICH_AUTH_TYPE_API_KEY
import com.alpha.showcase.common.networkfile.storage.remote.IMMICH_AUTH_TYPE_BEARER
import com.alpha.showcase.common.networkfile.storage.remote.ImmichSource
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.ui.play.DataWithType
import com.alpha.showcase.common.ui.play.ImmichPlaybackSession
import com.alpha.showcase.common.utils.SUPPORT_MIME_FILTER_VIDEO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update

class ImmichSourceRepo : SourceRepository<ImmichSource, DataWithType> {

    private val api by lazy {
        ImmichApi()
    }
    override suspend fun getItem(remoteApi: ImmichSource): Result<DataWithType> {
        TODO("Not yet implemented")
    }

    override suspend fun getItems(
        remoteApi: ImmichSource,
        recursive: Boolean,
        filter: ((DataWithType) -> Boolean)?
    ): Result<List<DataWithType>> = listItems(remoteApi, filter, null)

    internal suspend fun listItems(
        remoteApi: ImmichSource,
        filter: ((DataWithType) -> Boolean)?,
        session: ImmichPlaybackSession?,
    ): Result<List<DataWithType>> {
        return try {
            val headers: Map<String, String>?
            val album = when (remoteApi.authType) {
                IMMICH_AUTH_TYPE_API_KEY -> {
                    val apiKey = RConfig.decryptAsync(requireNotNull(remoteApi.apiKey))
                    headers = mapOf("x-api-key" to apiKey)
                    val albums = api.getAlbumsWithApikey(remoteApi.url, apiKey)
                    if (albums.isNullOrEmpty()) return Result.failure(Exception("Invalid api key"))
                    val selected = albums.find { it.albumName == remoteApi.album }
                        ?: return Result.failure(Exception("${remoteApi.album} Not Found!"))
                    api.getAlbumWithApikey(remoteApi.url, apiKey, selected.id)
                }
                IMMICH_AUTH_TYPE_BEARER -> {
                    val user = requireNotNull(remoteApi.user)
                    val login = api.login(remoteApi.url, LoginRequest(
                        user, RConfig.decryptAsync(requireNotNull(remoteApi.pass))
                    ))
                    val token = login?.accessToken?.takeIf { it.isNotBlank() }
                        ?: return Result.failure(Exception("Auth Error ${login?.message.orEmpty()}"))
                    // Login can invalidate the previous token even if listing the album fails.
                    session?.updateLogin(user, login.userId, token)
                    val bearer = "Bearer $token"
                    headers = if (session == null) mapOf("Authorization" to bearer) else null
                    val selected = api.getAlbumsWithAccessToken(remoteApi.url, bearer)
                        ?.find { it.albumName == remoteApi.album }
                        ?: return Result.failure(Exception("${remoteApi.album} Not Found!"))
                    api.getAlbumWithAccessToken(remoteApi.url, bearer, selected.id)
                }
                else -> return Result.failure(Exception("Unsupported auth type"))
            } ?: return Result.failure(Exception("Empty album!"))

            val items = album.assets.mapNotNull { asset ->
                val url = if (asset.originalMimeType in SUPPORT_MIME_FILTER_VIDEO) {
                    genVideoUrl(remoteApi.url, asset.id)
                } else genImageUrl(remoteApi.url, asset.id)
                DataWithType(
                    data = url,
                    type = asset.originalMimeType,
                    extra = headers,
                    immichSession = session,
                    contentVersion = asset.checksum.ifBlank { asset.fileModifiedAt },
                ).takeIf { filter?.invoke(it) != false }
            }
            session?.albumRevision?.update { it + 1 }
            Result.success(items)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            ex.printStackTrace()
            Result.failure(ex)
        }
    }


    private fun genImageUrl(url: String, id: String): String {
        return "${url.trimEnd('/')}/api/assets/$id/thumbnail?size=preview"
    }

    private fun genVideoUrl(url: String, id: String): String {
        return "${url.trimEnd('/')}/api/assets/$id/original"
    }

}
