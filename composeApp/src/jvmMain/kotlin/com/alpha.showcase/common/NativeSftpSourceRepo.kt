package com.alpha.showcase.common

import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Sftp
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.repo.SftpSourceRepo
import com.alpha.showcase.common.utils.getExtension
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Vector

class NativeSftpSourceRepo(
    private val openChannel: (Session, Int) -> ChannelSftp = { session, timeout ->
        session.connect(timeout)
        session.openChannel("sftp") as ChannelSftp
    },
) : SftpSourceRepo {

    override suspend fun getItem(remoteApi: Sftp): Result<NetworkFile> {
        TODO("Not yet implemented")
    }

    override suspend fun getItems(
        remoteApi: Sftp,
        recursive: Boolean,
        filter: ((NetworkFile) -> Boolean)?,
    ): Result<List<NetworkFile>> = withConnection(remoteApi, 30_000, "SFTP operation") { path ->
        val files = if (recursive) listFilesRecursively(remoteApi, path) else listFiles(remoteApi, path)
        if (filter == null) files else files.filter(filter)
    }

    override suspend fun getFileDirItems(remoteApi: Sftp): Result<List<NetworkFile>> =
        withConnection(remoteApi, 15_000, "SFTP directory listing") { path ->
            listFilesAndDirs(remoteApi, path)
        }

    // Keep the handles local. A cancelled blocking listing can outlive its playback page.
    private suspend fun withConnection(
        remoteApi: Sftp,
        timeoutMillis: Long,
        operation: String,
        fetch: suspend ChannelSftp.(String) -> List<NetworkFile>,
    ): Result<List<NetworkFile>> = try {
        withContext(Dispatchers.IO) {
            val session = JSch().getSession(remoteApi.user, remoteApi.host, remoteApi.port)
            var channel: ChannelSftp? = null
            try {
                val client = withTimeout(15_000) {
                    session.setPassword(RConfig.decryptBlocking(remoteApi.passwd))
                    session.setConfig("StrictHostKeyChecking", "no")
                    session.setConfig("file.encoding", "UTF-8")
                    session.timeout = 15_000
                    openChannel(session, 15_000).also {
                        channel = it
                        currentCoroutineContext().ensureActive()
                        it.connect(15_000)
                        it.setFilenameEncoding("UTF-8")
                    }
                }
                val path = if (remoteApi.path.startsWith("/")) remoteApi.path else "/${remoteApi.path}"
                Result.success(withTimeout(timeoutMillis) { client.fetch(path) })
            } finally {
                try {
                    channel?.exit()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    session.disconnect()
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

    private suspend fun ChannelSftp.readDirectory(path: String): Vector<ChannelSftp.LsEntry> {
        currentCoroutineContext().ensureActive()
        @Suppress("UNCHECKED_CAST")
        val entries = ls(path) as Vector<ChannelSftp.LsEntry>
        currentCoroutineContext().ensureActive()
        return entries
    }

    private suspend fun ChannelSftp.listFiles(remoteApi: Sftp, path: String): List<NetworkFile> {
        val files = mutableListOf<NetworkFile>()
        
        try {
            val entries = readDirectory(path)
            
            for (entry in entries) {
                if (entry.filename == "." || entry.filename == "..") continue
                
                if (!entry.attrs.isDir) {
                    val fullPath = if (path.endsWith("/")) {
                        "$path${entry.filename}"
                    } else {
                        "$path/${entry.filename}"
                    }
                    
                    val networkFile = NetworkFile(
                        remoteApi,
                        "sftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                        entry.filename,
                        false,
                        entry.attrs.size,
                        entry.filename.getExtension(),
                        (entry.attrs.mTime * 1000L).toString()
                    )
                    files.add(networkFile)
                }
            }
        } catch (e: Exception) {
            throw e
        }
        
        return files
    }

    private suspend fun ChannelSftp.listFilesRecursively(remoteApi: Sftp, path: String): List<NetworkFile> {
        val allFiles = mutableListOf<NetworkFile>()
        
        try {
            val entries = readDirectory(path)
            
            for (entry in entries) {
                if (entry.filename == "." || entry.filename == "..") continue
                
                val fullPath = if (path.endsWith("/")) {
                    "$path${entry.filename}"
                } else {
                    "$path/${entry.filename}"
                }
                
                if (entry.attrs.isDir) {
                    allFiles.addAll(listFilesRecursively(remoteApi, fullPath))
                } else {
                    val networkFile = NetworkFile(
                        remoteApi,
                        "sftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                        entry.filename,
                        false,
                        entry.attrs.size,
                        entry.filename.getExtension(),
                        (entry.attrs.mTime * 1000L).toString()
                    )
                    allFiles.add(networkFile)
                }
            }
        } catch (e: Exception) {
            throw e
        }
        
        return allFiles
    }

    private suspend fun ChannelSftp.listFilesAndDirs(remoteApi: Sftp, path: String): List<NetworkFile> {
        val files = mutableListOf<NetworkFile>()
        
        try {
            val entries = readDirectory(path)
            
            for (entry in entries) {
                if (entry.filename == "." || entry.filename == "..") continue
                
                val fullPath = if (path.endsWith("/")) {
                    "$path${entry.filename}"
                } else {
                    "$path/${entry.filename}"
                }
                
                val networkFile = NetworkFile(
                    remoteApi,
                    if (entry.attrs.isDir) fullPath else "sftp://${remoteApi.host}:${remoteApi.port}$fullPath",
                    entry.filename,
                    entry.attrs.isDir,
                    entry.attrs.size,
                    if (entry.attrs.isDir) "" else entry.filename.getExtension(),
                    (entry.attrs.mTime * 1000L).toString()
                )
                files.add(networkFile)
            }
        } catch (e: Exception) {
            throw e
        }
        
        return files
    }
}
