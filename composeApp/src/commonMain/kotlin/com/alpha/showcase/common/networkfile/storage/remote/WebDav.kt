@file:OptIn(ExperimentalTime::class, ExperimentalSerializationApi::class)

package com.alpha.showcase.common.networkfile.storage.remote

import com.alpha.showcase.common.networkfile.storage.WEBDAV
import com.alpha.showcase.common.networkfile.util.RConfig
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.set
import kotlin.time.Clock
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import randomUUID
import kotlin.time.ExperimentalTime

@Serializable
@SerialName("WEBDAV")
data class WebDav(
  override val id: String = randomUUID(),
  val url: String,
  override val user: String,
  override val passwd: String,
  override val name: String,
  override val path: String = "/",
  override val isCrypt: Boolean = false,
  override val description: String = "",
  // Keep the serialized cache key stable even within the creation millisecond.
  @EncodeDefault
  override val addTime: Long = Clock.System.now().toEpochMilliseconds(),
  override val lock: String = "",
  override val schema: String = "webdav"
): RemoteStorage() {

  override val host: String
    get() = Url(prefixProtocolUrl()).host

  override val port: Int
    get() {
      val p = Url(prefixProtocolUrl()).port
      return if(p == -1) WEBDAV.defaultPort else p
    }

  override fun genRcloneOption(): List<String> {

    val options = ArrayList<String>()
    options.add(name)
    options.add("webdav")
    options.add("url")
    options.add(getRealUrl())
    options.add("vendor")
    options.add("other")
    options.add("user")
    options.add(user)
    options.add("pass")
    options.add(RConfig.decryptBlocking(passwd))
    return options
  }

  override fun genRcloneConfig(): Map<String, String> {
    val config = mutableMapOf<String, String>()
//    config["type"] = "webdav"
//    config["url"] = getRealUrl()
//    config["vendor"] = "other"
//    config["user"] = user
//    config["pass"] = RConfig.decryptBlocking(passwd)
    return config
  }


  private fun getRealUrl(): String{
    val parsedUrl = Url(prefixProtocolUrl())

    val urlBuilder = URLBuilder().apply {
      this.protocol = parsedUrl.protocol
      this.host = parsedUrl.host
      this.port = parsedUrl.port
      this.pathSegments = parsedUrl.rawSegments
    }
    return urlBuilder.buildString()
  }

  private fun prefixProtocolUrl(): String{
    return if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)){
      url
    }else {
      "http://$url"
    }
  }
}
