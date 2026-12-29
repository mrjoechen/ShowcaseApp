package com.alpha.showcase.common.networkfile

import io.github.aakira.napier.Napier
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import com.alpha.showcase.common.utils.decodeUrlPath
import io.ktor.utils.io.core.toByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import nl.adaptivity.xmlutil.ExperimentalXmlUtilApi
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.DefaultXmlSerializationPolicy
import nl.adaptivity.xmlutil.serialization.XML
import nl.adaptivity.xmlutil.serialization.XmlElement
import nl.adaptivity.xmlutil.serialization.XmlSerialName
import nl.adaptivity.xmlutil.serialization.XmlValue
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class WebDavClient(
    private val baseUrl: String,
    private val username: String,
    private val password: String
) : AutoCloseable {

    private val client = HttpClient {
        expectSuccess = true
        install(HttpTimeout)
        install(Logging) {
            // PROPFIND uses Basic auth; never expose credentials or full bodies in browser logs.
            level = LogLevel.INFO
            sanitizeHeader { header ->
                header.equals(HttpHeaders.Authorization, ignoreCase = true)
            }
            logger = object : Logger {
                override fun log(message: String) {
                    Napier.i(message)
                }
            }
        }
    }

    override fun close() = client.close()

    suspend fun listFiles(directory: String): List<WebDavFile> {
        val url = "$baseUrl${if (directory.startsWith("/")) directory else "/$directory"}"
        val response: HttpResponse = client.request(url) {
            method = HttpMethod("PROPFIND")
            // Bound each listing independently. A stalled directory must not
            // keep the refresh loop waiting forever for this scan to settle.
            timeout { requestTimeoutMillis = 30_000L }
            headers {
                append(HttpHeaders.Authorization, "Basic ${getAuthHeader()}")
                append(HttpHeaders.Depth, "1")
            }
        }
        check(response.status.value == 207 || response.status == HttpStatusCode.OK) {
            "Incomplete WebDAV listing (HTTP ${response.status.value})"
        }
        return parseWebDavResponse(directory, response.body<String>())
    }

    suspend fun downloadFile(filePath: String): ByteArray {
        val url = "$baseUrl/$filePath"
        val response: HttpResponse = client.get(url) {
            headers {
                append(HttpHeaders.Authorization, "Basic ${getAuthHeader()}")
            }
        }
        return response.body<ByteArray>()
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun getAuthHeader(): String {
        val authString = "$username:$password"
        return Base64.encode(authString.toByteArray())
    }

    @OptIn(ExperimentalXmlUtilApi::class)
    val xml: XML by lazy {
        XML {
            xmlVersion = XmlVersion.XML10
            xmlDeclMode = XmlDeclMode.Auto
            indentString = "  "
            repairNamespaces = true
            policy = DefaultXmlSerializationPolicy {
                autoPolymorphic = false
                pedantic = false
                ignoreNamespaces()
                ignoreUnknownChildren()
            }
        }
    }


    private fun parseWebDavResponse(directory: String, responseBody: String): List<WebDavFile> {
        val multistatus = xml.decodeFromString(Multistatus.serializer(), responseBody)
        // A depth-one listing of an empty directory still includes the directory
        // itself. A bare multistatus cannot confirm that the folder was emptied.
        check(multistatus.error == null) { "Incomplete WebDAV directory response" }
        val self = decodeUrlPath(directory).trim('/')
        var foundDirectory = false
        val files = multistatus.responses.mapNotNull { response ->
            val props = response.readableProperties()
            val type = checkNotNull(props.firstNotNullOfOrNull { it.resourcetype }) {
                "Missing WebDAV resource type"
            }
            val href = response.href.trim()
            check(href.isNotEmpty()) { "Missing WebDAV resource path" }
            val path = if (href.startsWith("https://", true) || href.startsWith("http://", true)) {
                Url(href).encodedPath
            } else href
            val isDirectory = type.collection != null
            val isSelf = decodeUrlPath(path).trim('/') == self
            check(isDirectory || (!isSelf && !path.endsWith('/'))) { "Invalid WebDAV directory type" }
            // The server may put the requested directory anywhere in the list.
            if (isSelf) {
                foundDirectory = true
                return@mapNotNull null
            }
            val rawName = props.firstNotNullOfOrNull { it.displayname } ?: path.trimEnd('/').substringAfterLast('/')
            WebDavFile(
                name = decodeUrlPath(rawName),
                path = path,
                isDirectory = isDirectory,
                lastModified = props.firstNotNullOfOrNull { it.getlastmodified }.orEmpty(),
                creationDate = props.firstNotNullOfOrNull { it.creationdate }.orEmpty(),
                contentLength = props.firstNotNullOfOrNull { it.getcontentlength }?.toLongOrNull() ?: 0,
                eTag = props.firstNotNullOfOrNull { it.getetag }.orEmpty(),
                contentType = props.firstNotNullOfOrNull { it.getcontenttype }.orEmpty()
            )
        }
        check(foundDirectory) { "Missing requested WebDAV directory" }
        return files
    }
}

private fun String.davStatusCode(): Int? =
    trim().takeIf { it.startsWith("HTTP/") }
        ?.substringAfter(' ', "")?.trimStart()?.substringBefore(' ')?.toIntOrNull()

// HTTP 207 reports each resource separately. Validating every entry is essential
// before any missing path may be interpreted as a deletion by the cache.
private fun Response.readableProperties(): List<Prop> {
    check(error == null && (status == null || status.davStatusCode() == 200)) {
        "WebDAV resource unavailable"
    }
    return propstats.mapNotNull { part ->
        when (part.status.davStatusCode()) {
            200 -> part.prop
            // Missing optional properties (e.g. ETag) are common. The resource
            // type must still be available in a successful property group.
            404 -> {
                check(part.prop.resourcetype == null) { "WebDAV resource type unavailable" }
                null
            }
            else -> error("Unreadable WebDAV resource properties")
        }
    }
}

@Serializable
@XmlSerialName("multistatus", "DAV:", "D")
data class Multistatus(
    @XmlElement(true)
    val responses: List<Response>,
    @XmlElement
    @XmlSerialName("error", "DAV:", "D")
    val error: Unit? = null,
)

@Serializable
@XmlSerialName("response", "DAV:", "D")
data class Response(
    @XmlElement
    @XmlSerialName("href", "DAV:", "D")
    val href: String,
    @XmlElement(true)
    val propstats: List<Propstat> = emptyList(),
    @XmlElement
    @XmlSerialName("status", "DAV:", "D")
    val status: String? = null,
    @XmlElement
    @XmlSerialName("error", "DAV:", "D")
    val error: Unit? = null,
)

@Serializable
@XmlSerialName("propstat", "DAV:", "D")
data class Propstat(
    @XmlSerialName("prop", "DAV:", "D")
    val prop: Prop,
    @XmlElement
    @XmlSerialName("status", "DAV:", "D")
    val status: String
)

@Serializable
@XmlSerialName("prop", "DAV:", "D")
data class Prop(
    @XmlElement
    @XmlSerialName("getcontenttype", "DAV:", "D")
    val getcontenttype: String? = null,
    @XmlElement
    @XmlSerialName("getcontentlength", "DAV:", "D")
    val getcontentlength: String? = null,
    @XmlElement
    @XmlSerialName("getetag", "DAV:", "D")
    val getetag: String? = null,
    @XmlElement
    @XmlSerialName("getlastmodified", "DAV:", "D")
    val getlastmodified: String? = null,
    @XmlElement
    @XmlSerialName("creationdate", "DAV:", "D")
    val creationdate: String? = null,
    @XmlSerialName("resourcetype", "DAV:", "D")
    val resourcetype: ResourceType? = null,
    @XmlElement
    @XmlSerialName("displayname", "DAV:", "D")
    val displayname: String? = null,
    @XmlElement
    @XmlSerialName("supportedlock", "DAV:", "D")
    val supportedlock: SupportedLock? = null,
    @XmlElement(true)
    val otherProps: List<OtherProp> = emptyList()
)

@Serializable
@XmlSerialName("resourcetype", "DAV:", "D")
data class ResourceType(
    @XmlElement(false)
    @XmlSerialName("collection", "DAV:", "D")
    val collection: Unit? = null
)

@Serializable
@XmlSerialName("supportedlock", "DAV:", "D")
data class SupportedLock(
    @XmlElement(true)
    val lockentries: List<LockEntry> = emptyList()
)

@Serializable
@XmlSerialName("lockentry", "DAV:", "D")
data class LockEntry(
    @XmlSerialName("lockscope", "DAV:", "D")
    val lockscope: LockScope,
    @XmlSerialName("locktype", "DAV:", "D")
    val locktype: LockType
)

@Serializable
@XmlSerialName("lockscope", "DAV:", "D")
data class LockScope(
    @XmlElement(false)
    @XmlSerialName("exclusive", "DAV:", "D")
    val exclusive: Unit? = null,
    @XmlElement(false)
    @XmlSerialName("shared", "DAV:", "D")
    val shared: Unit? = null
)

@Serializable
@XmlSerialName("locktype", "DAV:", "D")
data class LockType(
    @XmlElement(false)
    @XmlSerialName("write", "DAV:", "D")
    val write: Unit? = null
)

@Serializable
data class OtherProp(
    @XmlSerialName("", "", "")
    val name: String,
    @XmlValue(true)
    val value: String
)
@Serializable
data class WebDavFile(
    @SerialName("name")
    val name: String,
    @SerialName("path")
    val path: String,
    @SerialName("isDirectory")
    val isDirectory: Boolean,
    @SerialName("lastModified")
    val lastModified: String,
    @SerialName("creationDate")
    val creationDate: String,
    @SerialName("contentLength")
    val contentLength: Long = 0,
    @SerialName("eTag")
    val eTag: String = "",
    @SerialName("contentType")
    val contentType: String = ""
)
