package com.alpha.showcase.common

import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Ftp
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.repo.FtpSourceRepo
import com.alpha.showcase.common.utils.getExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import java.io.IOException
import java.nio.charset.StandardCharsets

class NativeFtpSourceRepo(
    private val clientFactory: () -> FTPClient = ::FTPClient,
) : FtpSourceRepo {

    override suspend fun getItem(remoteApi: Ftp): Result<NetworkFile> {
        TODO("Not yet implemented")
    }

    override suspend fun getItems(
        remoteApi: Ftp,
        recursive: Boolean,
        filter: ((NetworkFile) -> Boolean)?,
    ): Result<List<NetworkFile>> = withConnection(remoteApi, 30_000, "FTP operation") { path ->
        val files = if (recursive) listFilesRecursively(remoteApi, path) else listFiles(remoteApi, path)
        if (filter == null) files else files.filter(filter)
    }

    override suspend fun getFileDirItems(remoteApi: Ftp): Result<List<NetworkFile>> =
        withConnection(remoteApi, 15_000, "FTP directory listing") { path ->
            listFilesAndDirs(remoteApi, path)
        }

    // Keep the handles local. A cancelled blocking listing can outlive its playback page.
    private suspend fun withConnection(
        remoteApi: Ftp,
        timeoutMillis: Long,
        operation: String,
        fetch: suspend FTPClient.(String) -> List<NetworkFile>,
    ): Result<List<NetworkFile>> = try {
        withContext(Dispatchers.IO) {
            val client = clientFactory()
            try {
                withTimeout(15_000) {
                    client.connectTimeout = 15_000
                    client.defaultTimeout = 15_000
                    // The data socket used by LIST is separate from the control socket.
                    @Suppress("DEPRECATION") // Android 24/25 lack java.time.Duration.
                    client.setDataTimeout(timeoutMillis.toInt())
                    client.controlEncoding = StandardCharsets.UTF_8.name()
                    client.connect(remoteApi.host, remoteApi.port)
                    currentCoroutineContext().ensureActive()
                    if (!client.login(remoteApi.user, RConfig.decryptBlocking(remoteApi.passwd))) {
                        throw IOException("FTP login failed (reply ${client.replyCode})")
                    }
                    client.enterLocalPassiveMode()
                    client.setFileType(FTPClient.BINARY_FILE_TYPE)
                    try {
                        client.sendCommand("OPTS UTF8 ON")
                    } catch (_: IOException) {
                        // Some servers do not support OPTS UTF8.
                    }
                }
                val path = if (remoteApi.path.startsWith("/")) remoteApi.path else "/${remoteApi.path}"
                Result.success(withTimeout(timeoutMillis) { client.fetch(path) })
            } finally {
                try {
                    if (currentCoroutineContext().isActive && client.isConnected) client.logout()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    client.disconnect()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.failure(Exception("$operation timed out", e))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    private suspend fun FTPClient.readDirectory(path: String): Array<FTPFile> {
        currentCoroutineContext().ensureActive()
        val files = listFiles(path)
        currentCoroutineContext().ensureActive()
        // Commons Net can return an empty or partial array even when LIST failed.
        // A rejected subdirectory invalidates the whole recursive listing.
        if (!FTPReply.isPositiveCompletion(replyCode)) {
            throw IOException("FTP directory listing failed (reply $replyCode)")
        }
        return files
    }

    // A missing LIST timestamp must not make an unchanged photo look new on every scan.
    // The cache key still includes the path and size when the server omits this field.
    private val FTPFile.modTime: String
        get() = timestamp?.timeInMillis?.toString().orEmpty()

    private suspend fun FTPClient.listFiles(remoteApi: Ftp, path: String): List<NetworkFile> {
        val files = mutableListOf<NetworkFile>()
        
        try {
            val ftpFiles = readDirectory(path)
            
            for (ftpFile in ftpFiles) {
                if (ftpFile.name == "." || ftpFile.name == "..") continue

                if (ftpFile.isFile) {
                    val fullPath = if (path.endsWith("/")) {
                        "$path${ftpFile.name}"
                    } else {
                        "$path/${ftpFile.name}"
                    }

                    val networkFile = NetworkFile(
                        remoteApi,
                        "ftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                        ftpFile.name,
                        false,
                        ftpFile.size,
                        ftpFile.name.getExtension(),
                        ftpFile.modTime
                    )
                    files.add(networkFile)
                }
            }
        } catch (e: Exception) {
            throw e
        }
        
        return files
    }

    private suspend fun FTPClient.listFilesRecursively(remoteApi: Ftp, path: String): List<NetworkFile> {
        val allFiles = mutableListOf<NetworkFile>()

        try {
            val ftpFiles = readDirectory(path)

            for (ftpFile in ftpFiles) {
                if (ftpFile.name == "." || ftpFile.name == "..") continue

                val fullPath = if (path.endsWith("/")) {
                    "$path${ftpFile.name}"
                } else {
                    "$path/${ftpFile.name}"
                }

                if (ftpFile.isDirectory) {
                    allFiles.addAll(listFilesRecursively(remoteApi, fullPath))
                } else if (ftpFile.isFile) {
                    val networkFile = NetworkFile(
                        remoteApi,
                        "ftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                        ftpFile.name,
                        false,
                        ftpFile.size,
                        ftpFile.name.getExtension(),
                        ftpFile.modTime
                    )
                    allFiles.add(networkFile)
                }
            }
        } catch (e: Exception) {
            throw e
        }
        
        return allFiles
    }

    private suspend fun FTPClient.listFilesAndDirs(remoteApi: Ftp, path: String): List<NetworkFile> {
        val files = mutableListOf<NetworkFile>()
        
        try {
            val ftpFiles = readDirectory(path)
            
            for (ftpFile in ftpFiles) {
                if (ftpFile.name == "." || ftpFile.name == "..") continue
                
                val fullPath = if (path.endsWith("/")) {
                    "$path${ftpFile.name}"
                } else {
                    "$path/${ftpFile.name}"
                }
                
                val networkFile = NetworkFile(
                    remoteApi,
                    if (ftpFile.isDirectory) fullPath else "ftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                    ftpFile.name,
                    ftpFile.isDirectory,
                    ftpFile.size,
                    if (ftpFile.isDirectory) "" else ftpFile.name.getExtension(),
                    ftpFile.modTime
                )
                files.add(networkFile)
            }
        } catch (e: Exception) {
            throw e
        }
        
        return files
    }
}
