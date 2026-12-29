package com.alpha.showcase.common.repo

import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.utils.getMimeType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable

/** Every directory must complete successfully before the batch stream can commit. */
internal suspend fun streamSmbDirectory(
    remoteApi: Smb,
    shareName: String,
    directoryPath: String,
    recursive: Boolean,
    filter: ((NetworkFile) -> Boolean)?,
    batchSize: Int,
    onBatch: suspend (List<NetworkFile>) -> Unit,
    listDirectory: (String) -> Iterable<SmbDirectoryEntry>,
): Long {
    val safeBatchSize = batchSize.coerceAtLeast(1)
    val buffer = ArrayList<NetworkFile>(safeBatchSize)
    var emitted = 0L

    suspend fun flushBuffer() {
        if (buffer.isEmpty()) return
        currentCoroutineContext().ensureActive()
        onBatch(buffer.toList())
        emitted += buffer.size
        buffer.clear()
    }

    val pending = ArrayDeque<String>()
    pending.add(directoryPath)
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val currentDir = pending.removeLast()
        for (entry in listDirectory(currentDir)) {
            if (entry.name == "." || entry.name == "..") continue
            val relativePath = joinSmbPath(currentDir, entry.name)
            if (entry.isDirectory) {
                if (recursive) pending.add(relativePath)
                continue
            }
            val file = NetworkFile(
                remote = remoteApi,
                path = "smb://${remoteApi.host}:${remoteApi.port}/$shareName/$relativePath",
                fileName = entry.name,
                isDirectory = false,
                size = entry.size,
                mimeType = getMimeType(entry.name),
                modTime = entry.lastWriteTimeMillis.toString(),
            )
            if (filter?.invoke(file) == false) continue
            buffer.add(file)
            if (buffer.size >= safeBatchSize) flushBuffer()
        }
    }
    currentCoroutineContext().ensureActive()
    flushBuffer()
    return emitted
}

internal fun joinSmbPath(base: String, name: String): String {
    if (base.isBlank()) return name
    val normalizedBase = base.trim('/').ifBlank { return name }
    return "$normalizedBase/$name"
}

@Serializable
internal data class SmbBridgeResponse(
    val ok: Boolean,
    val error: String? = null,
    val sessionId: String? = null,
    val shares: List<SmbBridgeShare> = emptyList(),
    val entries: List<SmbDirectoryEntry>? = null,
) {
    fun directoryEntries(): List<SmbDirectoryEntry> {
        check(ok && error.isNullOrBlank()) { error ?: "SMB bridge request failed" }
        // Only an explicit [] confirms all files in this directory were removed.
        val listing = checkNotNull(entries) { "Missing SMB directory listing" }
        listing.forEach { checkSmbEntryName(it.name) }
        return listing
    }
}

internal fun checkSmbEntryName(name: String) {
    check(name.isNotEmpty() && '/' !in name && '\\' !in name && '\u0000' !in name) {
        "Invalid SMB directory entry"
    }
}

@Serializable
internal data class SmbBridgeShare(
    val name: String,
)

@Serializable
internal data class SmbDirectoryEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastWriteTimeMillis: Long,
)
