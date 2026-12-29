package com.alpha.showcase.common

import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.repo.SmbDirectoryEntry
import com.alpha.showcase.common.repo.SmbSourceRepo
import com.alpha.showcase.common.repo.streamSmbDirectory
import com.alpha.showcase.common.repo.checkSmbEntryName
import com.alpha.showcase.common.utils.getMimeType
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.RPCTransport
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

class NativeSmbSourceRepo(
    private val smbClientFactory: (SmbConfig) -> SMBClient = { SMBClient(it) },
) : SmbSourceRepo {

    private var smbClient: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var share: DiskShare? = null

    override suspend fun getItem(remoteApi: Smb): Result<NetworkFile> {
        TODO("Not yet implemented")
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
    ): Result<Long> {
        return try {
            initConnection(remoteApi, 15000)
            val total = withContext(Dispatchers.IO) {
                withTimeout(30000) {
                    val shareName = extractShareNameFromPath(remoteApi.path)
                    if (shareName.isBlank()) {
                        // A server root exposes shares, not media files.
                        if (!recursive) listFilesAndDirs(remoteApi)
                        0L
                    } else {
                        streamSmbDirectory(
                            remoteApi, shareName, getPathWithoutShare(remoteApi.path),
                            recursive, filter, batchSize, onBatch, ::listDirectory,
                        )
                    }
                }
            }

            Result.success(total)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            e.printStackTrace()
            Result.failure(Exception("SMB operation timed out"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        } finally {
            closeConnection()
        }
    }

    private fun listDirectory(path: String): Iterable<SmbDirectoryEntry> =
        checkNotNull(share).list(path).asSequence().map { file ->
            checkSmbEntryName(file.fileName)
            SmbDirectoryEntry(
                name = file.fileName,
                isDirectory = file.fileAttributes.toInt() and 0x10 != 0,
                size = file.endOfFile,
                lastWriteTimeMillis = file.lastWriteTime.toEpochMillis(),
            )
        }.asIterable()

    private suspend fun initConnection(remoteApi: Smb, timeout: Long = 15000) {
        withContext(Dispatchers.IO) {
            withTimeout(timeout) {
                // SMBJ uses blocking reads, which a coroutine timeout alone cannot interrupt.
                val config = SmbConfig.builder()
                    .withTimeout(30, TimeUnit.SECONDS)
                    .withSoTimeout(30, TimeUnit.SECONDS)
                    .build()
                smbClient = smbClientFactory(config)
                connection = smbClient!!.connect(remoteApi.host, remoteApi.port)
                val authContext = AuthenticationContext(
                    remoteApi.user,
                    RConfig.decryptBlocking(remoteApi.passwd).toCharArray(),
                    null
                )

                session = connection!!.authenticate(authContext)
                val shareName = extractShareNameFromPath(remoteApi.path)
                if (shareName.isNotBlank()) {
                    share = session!!.connectShare(shareName) as DiskShare
                }
            }
        }
    }

    private fun extractShareNameFromPath(path: String): String {
        val cleanPath = path.removePrefix("/").removeSuffix("/")
        return if (cleanPath.contains("/")) {
            cleanPath.substringBefore("/")
        } else {
            cleanPath.ifEmpty { "" }
        }
    }

    private fun getPathWithoutShare(path: String): String {
        val cleanPath = path.removePrefix("/")
        return if (cleanPath.contains("/")) {
            cleanPath.substringAfter("/")
        } else {
            ""
        }
    }

    private suspend fun listFilesAndDirs(remoteApi: Smb): List<NetworkFile> {
        val shareName = extractShareNameFromPath(remoteApi.path)
        val directoryPath = getPathWithoutShare(remoteApi.path)

        return try {
            withContext(Dispatchers.IO) {
                if (shareName.isEmpty()) {
                    val transport: RPCTransport? = SMBTransportFactories.SRVSVC.getTransport(session)
                    val serverService = ServerService(transport)

                    val sharePaths = serverService.shares1.mapNotNull {
                        if (!(it.type.hasBits(ShareTypes.STYPE_PRINTQ.value)
                                    || it.type.hasBits(ShareTypes.STYPE_DEVICE.value)
                                    || it.type.hasBits(ShareTypes.STYPE_IPC.value))
                        ) {
                            it.netName
                        } else {
                            null
                        }
                    }
                    sharePaths.map {
                        NetworkFile(
                            remoteApi,
                            it,
                            it,
                            true,
                            0,
                            "",
                            "",
                            true
                        )
                    }
                } else {
                    listDirectory(directoryPath).mapNotNull { entry ->
                        if (entry.name == "." || entry.name == "..") return@mapNotNull null
                        val fullPath = if (directoryPath.isEmpty()) entry.name else "$directoryPath/${entry.name}"
                        NetworkFile(
                            remoteApi,
                            if (entry.isDirectory) "$shareName/$fullPath" else "smb://${remoteApi.host}:${remoteApi.port}/$shareName/$fullPath",
                            entry.name,
                            entry.isDirectory,
                            entry.size,
                            getMimeType(entry.name),
                            entry.lastWriteTimeMillis.toString(),
                        )
                    }
                }
            }

        } catch (e: Exception) {
            e.printStackTrace()
            throw e
        }
    }

    private suspend fun closeConnection() {
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                // Disconnecting a share can fail after a network outage. Still release
                // the underlying transport and client before the next refresh.
                for (resource in listOfNotNull<AutoCloseable>(share, session, connection, smbClient)) {
                    try {
                        resource.close()
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        } finally {
            share = null
            session = null
            connection = null
            smbClient = null
        }
    }


    override suspend fun getFileDirItems(remoteApi: Smb): Result<List<NetworkFile>> {
        return try {
            initConnection(remoteApi, 15000)
            val files = withContext(Dispatchers.IO) {
                withTimeout(15000) {
                    listFilesAndDirs(remoteApi)
                }
            }
            Result.success(files)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            e.printStackTrace()
            Result.failure(Exception("SMB directory listing timed out"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        } finally {
            closeConnection()
        }
    }
}

fun Int.hasBits(bits: Int): Boolean = this and bits == bits

infix fun Int.andInv(other: Int): Int = this and other.inv()
