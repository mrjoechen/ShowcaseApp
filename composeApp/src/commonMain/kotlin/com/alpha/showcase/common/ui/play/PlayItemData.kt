package com.alpha.showcase.common.ui.play

import coil3.toUri
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.utils.IMAGE_EXT_SUPPORT
import com.alpha.showcase.common.utils.SUPPORT_MIME_FILTER_IMAGE
import com.alpha.showcase.common.utils.SUPPORT_MIME_FILTER_VIDEO
import com.alpha.showcase.common.utils.VIDEO_EXT_SUPPORT
import com.alpha.showcase.common.utils.getExtension
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UrlWithAuth(
    @SerialName("url")
    val url: String,
    @SerialName("key")
    val key: String,
    @SerialName("value")
    val value: String,
    val cacheKey: String? = null,
    val origin: PlaybackFileOrigin? = null,
) {
    override fun toString() = url
}

/** Descriptive source metadata survives URL conversion without copying source credentials. */
@Serializable
data class PlaybackFileOrigin(val sourceName: String, val sourceProtocol: String, val fileName: String)

/** Shared only by one playback session. Rotating credentials never change a media item's hash. */
class ImmichPlaybackSession internal constructor() {
    internal class Login(val cacheIdentity: String, val userId: String?, val bearer: String, val revision: Int)
    internal val login = MutableStateFlow<Login?>(null)
    internal val albumRevision = MutableStateFlow(0)

    internal fun updateLogin(username: String, userId: String?, token: String) {
        val id = userId?.takeIf { it.isNotBlank() }
        check(token.isNotBlank() && (id != null || username.isNotBlank())) { "Missing Immich credentials" }
        login.update { old ->
            // The configured username is fixed for this session. Some login responses omit
            // the server ID. Pin it when available without invalidating existing cache keys.
            check(old?.userId == null || id == null || old.userId == id) { "Immich account changed" }
            val bearer = "Bearer $token"
            if (old?.bearer == bearer && (id == null || id == old.userId)) return@update old
            val identity = old?.cacheIdentity ?: if (id != null) "id:$id" else "user:$username"
            val revision = if (old?.bearer == bearer) old.revision else (old?.revision ?: 0) + 1
            Login(identity, id ?: old?.userId, bearer, revision)
        }
    }
}

internal sealed class ImmichImageFailure(status: Int, val revision: Int) : Exception("HTTP $status") {
    class Unauthorized(revision: Int) : ImmichImageFailure(401, revision)
    class MissingPreview(revision: Int) : ImmichImageFailure(404, revision)
}

data class DataWithType(
    val data: Any,
    val type: String,
    val extra: Map<String, String>? = null,
    internal val immichSession: ImmichPlaybackSession? = null,
    internal val contentVersion: String? = null,
)

fun DataWithType.isImage() =
    type.lowercase() in IMAGE_EXT_SUPPORT || type.lowercase() in SUPPORT_MIME_FILTER_IMAGE

fun DataWithType.isVideo() =
    type.lowercase() in VIDEO_EXT_SUPPORT || type.lowercase() in SUPPORT_MIME_FILTER_VIDEO

fun Any.isVideo() =
    (this is UrlWithAuth && this.url.isNotEmpty() && this.url.getExtension().lowercase() in VIDEO_EXT_SUPPORT)
            || (this is String && this.isNotEmpty() && this.getExtension().lowercase() in VIDEO_EXT_SUPPORT)
            || (this is DataWithType && this.isVideo())
            || (this is NetworkFile && (this.mimeType.lowercase() in SUPPORT_MIME_FILTER_VIDEO || this.path.getExtension().lowercase() in VIDEO_EXT_SUPPORT))


fun Any.isImage() = (this is UrlWithAuth && this.url.isNotEmpty() && this.url.getExtension().lowercase() in IMAGE_EXT_SUPPORT)
        || (this is String && this.isNotEmpty() && this.getExtension().lowercase() in IMAGE_EXT_SUPPORT)
        || (this is DataWithType && this.isImage())
        || (this is NetworkFile && (this.mimeType.lowercase() in SUPPORT_MIME_FILTER_IMAGE || this.path.getExtension().lowercase() in IMAGE_EXT_SUPPORT))


fun String.removeQueryParameter(): String {
    val uri = this.toUri()
    val scheme = uri.scheme
    val host = uri.authority
    val path = uri.path
    return "$scheme://$host$path"
}
