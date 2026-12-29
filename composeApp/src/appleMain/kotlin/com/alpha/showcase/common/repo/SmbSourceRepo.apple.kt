package com.alpha.showcase.common.repo

import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.smb.invokeRegisteredSmbBridge
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.utils.getMimeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

actual fun createSmbSourceRepo(): SmbSourceRepo? = IosSmbSourceRepo()

private class IosSmbSourceRepo : SmbSourceRepo {

    private val bridgeJson = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun getItem(remoteApi: Smb): Result<NetworkFile> {
        return Result.failure(UnsupportedOperationException("Not implemented"))
    }

    override suspend fun getItems(
        remoteApi: Smb,
        recursive: Boolean,
        filter: ((NetworkFile) -> Boolean)?
    ): Result<List<NetworkFile>> {
        val files = mutableListOf<NetworkFile>()
        val streamResult = streamItems(remoteApi, recursive, filter) { batch ->
            files.addAll(batch)
        }
        return if (streamResult.isSuccess) {
            Result.success(files)
        } else {
            Result.failure(streamResult.exceptionOrNull() ?: Exception("SMB operation failed"))
        }
    }

    override suspend fun streamItems(
        remoteApi: Smb,
        recursive: Boolean,
        filter: ((NetworkFile) -> Boolean)?,
        batchSize: Int,
        onBatch: suspend (List<NetworkFile>) -> Unit
    ): Result<Long> = withContext(Dispatchers.Default) {
        val (shareName, directoryPath) = extractShareAndDirectory(remoteApi.path)

        if (shareName.isBlank()) {
            return@withContext Result.success(0L)
        }

        return@withContext try {
            val count = withSession(remoteApi) { sessionId ->
                streamSmbDirectory(remoteApi, shareName, directoryPath, recursive, filter, batchSize, onBatch) {
                    listDirectory(sessionId, shareName, it)
                }
            }
            Result.success(count)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    override suspend fun getFileDirItems(remoteApi: Smb): Result<List<NetworkFile>> = withContext(Dispatchers.Default) {
        try {
            val (shareName, directoryPath) = extractShareAndDirectory(remoteApi.path)
            val files = withSession(remoteApi) { sessionId ->
                if (shareName.isBlank()) {
                    listShares(sessionId).map { share ->
                        NetworkFile(
                            remote = remoteApi,
                            path = share.name,
                            fileName = share.name,
                            isDirectory = true,
                            size = 0,
                            mimeType = "",
                            modTime = "",
                            isBucket = true,
                        )
                    }
                } else {
                    listDirectory(sessionId, shareName, directoryPath)
                        .filterNot { it.name == "." || it.name == ".." }
                        .map { entry ->
                            val relativePath = joinSmbPath(directoryPath, entry.name)
                            val fullPath = "$shareName/$relativePath"
                            val path = if (entry.isDirectory) {
                                fullPath
                            } else {
                                "smb://${remoteApi.host}:${remoteApi.port}/$fullPath"
                            }

                            NetworkFile(
                                remote = remoteApi,
                                path = path,
                                fileName = entry.name,
                                isDirectory = entry.isDirectory,
                                size = entry.size,
                                mimeType = getMimeType(entry.name),
                                modTime = entry.lastWriteTimeMillis.toString(),
                            )
                        }
                }
            }

            Result.success(files)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    private suspend fun <T> withSession(remoteApi: Smb, block: suspend (sessionId: String) -> T): T {
        val sessionId = openSession(remoteApi)
        return try {
            block(sessionId)
        } finally {
            closeSession(sessionId)
        }
    }

    private fun openSession(remoteApi: Smb): String {
        val response = invokeBridge(
            BridgeRequest(
                action = "open",
                host = remoteApi.host,
                port = remoteApi.port,
                user = remoteApi.user,
                password = RConfig.decryptBlocking(remoteApi.passwd),
            )
        )

        val sessionId = response.sessionId
        if (sessionId.isNullOrBlank()) {
            throw IllegalStateException("SMB bridge open response missing sessionId")
        }
        return sessionId
    }

    private fun closeSession(sessionId: String) {
        runCatching {
            invokeBridge(
                BridgeRequest(
                    action = "close",
                    sessionId = sessionId,
                )
            )
        }
    }

    private fun listShares(sessionId: String): List<SmbBridgeShare> {
        val response = invokeBridge(
            BridgeRequest(
                action = "listShares",
                sessionId = sessionId,
            )
        )
        return response.shares
    }

    private fun listDirectory(sessionId: String, share: String, path: String): List<SmbDirectoryEntry> {
        val response = invokeBridge(
            BridgeRequest(
                action = "listDirectory",
                sessionId = sessionId,
                share = share,
                path = path,
            )
        )
        return response.directoryEntries()
    }

    private fun invokeBridge(request: BridgeRequest): SmbBridgeResponse {
        val requestJson = bridgeJson.encodeToString(request)
        val responseJson = invokeRegisteredSmbBridge(requestJson)
        val response = bridgeJson.decodeFromString<SmbBridgeResponse>(responseJson)
        if (!response.ok) {
            throw IllegalStateException(response.error ?: "SMB bridge request failed")
        }
        return response
    }

    private fun extractShareAndDirectory(rawPath: String): Pair<String, String> {
        val pathWithoutScheme = if (rawPath.startsWith("smb://", ignoreCase = true)) {
            rawPath.removePrefix("smb://").substringAfter('/', "")
        } else {
            rawPath
        }

        val normalized = pathWithoutScheme
            .trim()
            .trim('/')

        if (normalized.isBlank()) {
            return "" to ""
        }

        val share = normalized.substringBefore('/')
        val directory = normalized.substringAfter('/', "")
        return share to directory
    }
}

@Serializable
private data class BridgeRequest(
    val action: String,
    val host: String? = null,
    val port: Int? = null,
    val user: String? = null,
    val password: String? = null,
    val sessionId: String? = null,
    val share: String? = null,
    val path: String? = null,
)
