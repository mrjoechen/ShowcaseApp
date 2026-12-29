import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.alpha.showcase.common.components.AndroidScreenFeature
import com.alpha.showcase.common.components.ScreenFeature
import com.alpha.showcase.api.github.GithubReleaseAsset
import com.alpha.showcase.common.update.UpdateInstallProgress
import com.alpha.showcase.common.update.verifyFileDigestOrThrow
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.PlatformFile
import okio.FileSystem
import okio.Path.Companion.toPath
import androidx.core.net.toUri
import android.content.pm.ApplicationInfo
import com.alpha.showcase.common.networkfile.model.LocalFile
import com.alpha.showcase.common.utils.Device
import com.alpha.showcase.common.versionHash
import com.alpha.showcase.common.versionName
import io.github.mrjoechen.Once
import io.github.mrjoechen.initialise
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.util.Locale
import java.util.TimeZone


lateinit var AndroidApp: Application
var currentActivity: androidx.activity.ComponentActivity? = null

object AndroidPlatform : Platform {
    override val platform: PLATFORM_TYPE = PLATFORM_TYPE.Android
    override val name: String = "${platform.platformName} ${Build.VERSION.SDK_INT}"
    override val isTelevision: Boolean
        get() = (AndroidApp.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_TELEVISION ||
            AndroidApp.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    override fun galleryPickerExtensions() = listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif", "bmp", "tif", "tiff")
    override suspend fun preparePhotoLocationAccess() =
        com.alpha.showcase.common.requestPhotoLocationAccess()
    override fun directoryPickerInitialDirectory(): DirectoryPickerLocation = DirectoryPickerLocation(
        // Some DocumentsUI versions crash while restoring this app's last-accessed
        // stack. Start at a root URI so the picker loads the location explicitly.
        DocumentsContract.buildRootUri("com.android.externalstorage.documents", "primary").toString()
    )

    override fun feedbackDeviceInfo(): FeedbackDeviceInfo {
        val manufacturer = Build.MANUFACTURER
        val model = if (manufacturer.equals(Build.UNKNOWN, ignoreCase = true) ||
            Build.MODEL.startsWith(manufacturer, ignoreCase = true)
        ) Build.MODEL else "$manufacturer ${Build.MODEL}"
        return FeedbackDeviceInfo(
            platform = PLATFORM_ANDROID,
            osVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            model = model,
        )
    }

    override fun openEmailApp(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) {
        val activity = currentActivity ?: return onResult(EmailComposeResult.ExternalAppUnavailable)
        val intent = Intent(Intent.ACTION_SENDTO, draft.mailtoUri.toUri())
            .putExtra(Intent.EXTRA_SUBJECT, draft.subject)
            .putExtra(Intent.EXTRA_TEXT, draft.body)
        val opened = try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        onResult(if (opened) EmailComposeResult.Handled else EmailComposeResult.ExternalAppUnavailable)
    }

    override fun openUrl(url: String) {
        val uri = url.toUri()
        val intent = Intent().apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        AndroidApp.startActivity(intent)
    }

    override fun getConfigDirectory(): String = AndroidApp.filesDir.absolutePath

    override fun getCacheDirectory(): String = AndroidApp.cacheDir.absolutePath

    override suspend fun downloadAndInstallUpdate(
        downloadUrl: String,
        fileName: String,
        expectedDigest: String?,
        expectedSizeBytes: Long?,
        onProgress: ((UpdateInstallProgress) -> Unit)?
    ): Result<Unit> {
        return withContext(Dispatchers.IO) {
            runCatching {
                val targetName = fileName.takeIf { it.isNotBlank() } ?: "showcase-update.apk"
                val apkName =
                    if (targetName.endsWith(".apk", ignoreCase = true)) targetName else "$targetName.apk"
                val updateDir = File(AndroidApp.cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updateDir, apkName)

                val connection = URL(downloadUrl).openConnection()
                val totalBytes = expectedSizeBytes?.takeIf { it > 0 }
                    ?: connection.contentLengthLong.takeIf { it > 0 }
                var downloadedBytes = 0L
                onProgress?.invoke(UpdateInstallProgress(downloadedBytes, totalBytes))

                connection.getInputStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            onProgress?.invoke(UpdateInstallProgress(downloadedBytes, totalBytes))
                        }
                    }
                }
                verifyFileDigestOrThrow(apkFile, expectedDigest)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !AndroidApp.packageManager.canRequestPackageInstalls()
                ) {
                    val permissionIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${AndroidApp.packageName}".toUri()
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    AndroidApp.startActivity(permissionIntent)
                    throw IllegalStateException("Please allow installing unknown apps, then retry")
                }

                val authority = "${AndroidApp.packageName}.fileprovider"
                val apkUri = FileProvider.getUriForFile(AndroidApp, authority, apkFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                AndroidApp.startActivity(installIntent)
            }
        }
    }

    override fun selectUpdateAssetForCurrentArchitecture(assets: List<GithubReleaseAsset>): GithubReleaseAsset? {
        if (assets.isEmpty()) return null
        val normalizedAssets = assets.map { it to it.name.lowercase(Locale.US) }

        Build.SUPPORTED_ABIS
            .asSequence()
            .map { it.lowercase(Locale.US) }
            .forEach { abi ->
                val candidate = normalizedAssets.firstOrNull { (_, name) ->
                    matchesAndroidAbi(name, abi)
                }?.first
                if (candidate != null) {
                    return candidate
                }
            }

        val universal = normalizedAssets.firstOrNull { (_, name) ->
            name.containsAnyMarker(ANDROID_UNIVERSAL_MARKERS)
        }?.first
        if (universal != null) return universal

        val noArchMarker = normalizedAssets.firstOrNull { (_, name) ->
            !name.containsAnyMarker(ANDROID_ARCH_MARKERS)
        }?.first
        if (noArchMarker != null) return noArchMarker

        return assets.firstOrNull()
    }

    override fun init() {
        Once.initialise()
    }

    override fun destroy() {

    }

    override fun getDevice(): Device{
        return Device(
            model = Build.MODEL,
            osName = "Android",
            name = getDeviceName(),
            oemName = Build.MANUFACTURER,
            osVersion = Build.VERSION.RELEASE,
            locale = Locale.getDefault().toString(),
            screenSize = getScreenSize(AndroidApp),
            appVersion = versionName,
            buildType = if (isDebug) "debug" else "release",
            appNameSpace = AndroidApp.packageName,
            appBuild = versionHash,
            osApi = Build.VERSION.SDK_INT.toString(),
            buildId = Build.ID,
            timezoneOffset = (TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000).toString(),
            carrierCountry = try {
                val telephonyManager =
                    AndroidApp.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val networkCountryIso = telephonyManager.networkCountryIso
                if (!TextUtils.isEmpty(networkCountryIso)) {
                    networkCountryIso
                }else {
                    null
                }
            } catch (e: java.lang.Exception) {
                e.printStackTrace()
                null
            },
            cpuArch = System.getProperty("os.arch"),
            carrierName = try {
                val telephonyManager =
                    AndroidApp.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val networkOperatorName = telephonyManager.networkOperatorName
                if (!TextUtils.isEmpty(networkOperatorName)) {
                    networkOperatorName
                }else {
                    null
                }
            } catch (e: java.lang.Exception) {
                e.printStackTrace()
                null
            }
        )
    }
    override fun directoryTraversalKey(path: String): String {
        val normalizedPath = path.trim()
        if (normalizedPath.isEmpty() || normalizedPath.startsWith("content://", ignoreCase = true)) {
            return normalizedPath
        }
        return File(normalizeLegacyLocalPath(normalizedPath)).canonicalPath
    }

    override fun listFiles(path: String): List<LocalFile> = listFiles(path, requireComplete = false)

    override fun listFilesForRefresh(path: String): List<LocalFile> = listFiles(path, requireComplete = true)

    private fun listFiles(path: String, requireComplete: Boolean): List<LocalFile> {
        val normalizedPath = path.trim()
        if (normalizedPath.isEmpty()) {
            check(!requireComplete) { "Missing local directory path" }
            return emptyList()
        }

        return if (normalizedPath.startsWith("content://", ignoreCase = true)) {
            listDocumentDirectory(normalizedPath, requireComplete)
        } else {
            // A background scan must not open a permission prompt during playback.
            if (!requireComplete) ensureLegacyStoragePermissionIfNeeded()
            val localPath = normalizeLegacyLocalPath(normalizedPath)
            FileSystem.SYSTEM.list(localPath.toPath()).map {
                val file = it.toFile()
                if (requireComplete) check(file.exists()) { "Local directory entry unavailable" }
                LocalFile(
                    file.toString(),
                    file.name,
                    file.isDirectory,
                    file.length(),
                    file.extension,
                    file.lastModified().toString()
                )
            }
        }
    }

    private fun listDocumentDirectory(uriString: String, requireComplete: Boolean): List<LocalFile> {
        val documentUri = uriString.toUri()
        val treeUri = documentUri.toTreeUriIfNeeded()

        if (!requireComplete) {
            persistUriPermissionIfPossible(documentUri)
            persistUriPermissionIfPossible(treeUri)
        }

        val documentId = runCatching {
            // Child document URIs retain the tree ID, but must list the child, not the tree root.
            DocumentsContract.getDocumentId(documentUri)
        }.getOrElse {
            runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        }
        if (documentId == null) {
            check(!requireComplete) { "Missing document directory ID" }
            return emptyList()
        }

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        fun query(): List<LocalFile> {
            val cursor = AndroidApp.contentResolver.query(childrenUri, projection, null, null, null)
            return readDocumentDirectory(treeUri, cursor, requireComplete)
        }
        return if (requireComplete) query() else runCatching { query() }.getOrDefault(emptyList())
    }

    private fun Cursor.checkDirectoryStatus() {
        val status = extras
        check(!status.getBoolean(DocumentsContract.EXTRA_LOADING) &&
            status.getCharSequence(DocumentsContract.EXTRA_ERROR) == null) {
            "Incomplete document directory"
        }
    }

    internal fun readDocumentDirectory(treeUri: Uri, cursor: Cursor?, requireComplete: Boolean): List<LocalFile> {
        if (cursor == null) {
            check(!requireComplete) { "Document directory unavailable" }
            return emptyList()
        }
        return cursor.use {
            // Providers can report partial results both at query time and while fetching rows.
            if (requireComplete) cursor.checkDirectoryStatus()
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeTypeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modTimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (requireComplete) check(idIndex >= 0 && mimeTypeIndex >= 0) { "Missing document columns" }

            buildList {
                while (cursor.moveToNext()) {
                    val childId = cursor.getStringOrNull(idIndex)
                    val mimeType = cursor.getStringOrNull(mimeTypeIndex).orEmpty()
                    if (requireComplete) {
                        check(!childId.isNullOrBlank() && mimeType.isNotBlank()) { "Incomplete document entry" }
                    }
                    if (childId == null) continue
                    val childPath = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId).toString()
                    val isDirectory = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                    add(
                        LocalFile(
                            path = childPath,
                            fileName = cursor.getStringOrNull(nameIndex) ?: childPath.substringAfterLast('/'),
                            isDirectory = isDirectory,
                            size = if (isDirectory) 0L else cursor.getLongOrDefault(sizeIndex),
                            mimeType = mimeType,
                            modTime = cursor.getLongOrDefault(modTimeIndex).toString(),
                        )
                    )
                }
                if (requireComplete) {
                    check(size == cursor.count) { "Truncated document directory" }
                    cursor.checkDirectoryStatus()
                }
            }
        }
    }

    private fun ensureLegacyStoragePermissionIfNeeded() {
        val activity = currentActivity ?: return

        val (required, requestCode) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            ) to 1101
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE) to 1100
        }

        val allGranted = required.all { permission ->
            ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) return

        activity.runOnUiThread {
            runCatching {
                activity.requestPermissions(required.toTypedArray(), requestCode)
            }
        }
    }

    private fun normalizeLegacyLocalPath(path: String): String {
        if (path.startsWith("file://", ignoreCase = true)) {
            return path.toUri().path ?: path
        }

        if (path.startsWith("/tree/primary:", ignoreCase = true)) {
            val relative = Uri.decode(path.removePrefix("/tree/primary:")).trimStart('/')
            return buildString {
                append(Environment.getExternalStorageDirectory().path)
                if (relative.isNotEmpty()) {
                    append("/")
                    append(relative)
                }
            }
        }

        return path
    }

    private fun Uri.toTreeUriIfNeeded(): Uri {
        if (pathSegments.contains("tree")) return this

        val authority = authority ?: return this
        val documentId = runCatching { DocumentsContract.getDocumentId(this) }.getOrNull() ?: return this
        return DocumentsContract.buildTreeDocumentUri(authority, documentId)
    }

    private fun persistUriPermissionIfPossible(uri: Uri) {
        val readWriteFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        val resolver = AndroidApp.contentResolver
        val persisted = runCatching {
            resolver.takePersistableUriPermission(uri, readWriteFlags)
        }.isSuccess

        if (!persisted) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun Cursor.getStringOrNull(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null

    private fun Cursor.getLongOrDefault(index: Int, default: Long = 0L): Long =
        if (index >= 0 && !isNull(index)) getLong(index) else default

    private fun matchesAndroidAbi(assetName: String, abi: String): Boolean {
        return when (abi) {
            "arm64-v8a" -> assetName.containsAnyMarker(ANDROID_ARM64_MARKERS)
            "armeabi-v7a" -> assetName.containsAnyMarker(ANDROID_ARMEABI_V7A_MARKERS)
            "x86_64" -> assetName.containsAnyMarker(ANDROID_X86_64_MARKERS)
            "x86" -> {
                assetName.contains("x86") &&
                    !assetName.containsAnyMarker(ANDROID_X86_64_MARKERS)
            }
            else -> {
                val compactAbi = abi.replace("-", "").replace("_", "")
                assetName.contains(abi) ||
                    assetName.contains(abi.replace("-", "_")) ||
                    (compactAbi.isNotBlank() && assetName.contains(compactAbi))
            }
        }
    }

    private fun String.containsAnyMarker(markers: Set<String>): Boolean {
        return markers.any { marker -> contains(marker) }
    }

    private val ANDROID_ARM64_MARKERS = setOf("arm64-v8a", "arm64_v8a", "arm64v8a", "aarch64", "arm64")
    private val ANDROID_ARMEABI_V7A_MARKERS = setOf("armeabi-v7a", "armeabi_v7a", "armeabiv7a", "armv7", "armeabi")
    private val ANDROID_X86_64_MARKERS = setOf("x86_64", "x86-64", "x8664", "amd64", "x64")
    private val ANDROID_UNIVERSAL_MARKERS = setOf("universal", "noarch", "all")
    private val ANDROID_ARCH_MARKERS = buildSet {
        addAll(ANDROID_ARM64_MARKERS)
        addAll(ANDROID_ARMEABI_V7A_MARKERS)
        addAll(ANDROID_X86_64_MARKERS)
        add("x86")
    }

    private fun getScreenSize(context: Context): String {
        /* Guess resolution based on the natural device orientation */

        val screenWidth: Int
        val screenHeight: Int
        val defaultDisplay: Display
        val size = Point()

        /* Use DeviceManager to avoid android.os.strictmode.IncorrectContextUseViolation when StrictMode is enabled on API 30. */
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val displayMetrics = context.resources.displayMetrics
        size.x = displayMetrics.widthPixels
        size.y = displayMetrics.heightPixels
        when (defaultDisplay.rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> {
                screenHeight = size.x
                screenWidth = size.y
            }

            else -> {
                screenWidth = size.x
                screenHeight = size.y
            }
        }

        /* Serialize screen resolution */
        return screenWidth.toString() + "x" + screenHeight
    }

    fun getDeviceName(): String {
        var deviceName = try {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S){
                Settings.Secure.getString(AndroidApp.contentResolver, "bluetooth_name")
            }else {
                Build.MODEL
            }
        } catch (e: Exception) {
            Build.MODEL
        }
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = Build.MODEL
        }
        return deviceName
    }
}

actual val isDebug: Boolean by lazy {
    AndroidApp.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}

actual fun getPlatform(): Platform = AndroidPlatform
actual fun randomUUID(): String = java.util.UUID.randomUUID().toString()
actual fun getScreenFeature(): ScreenFeature = AndroidScreenFeature(currentActivity!!)

actual fun ensureGalleryReadPermissionIfNeeded(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        return true
    }

    val activity = currentActivity ?: return false
    val granted = ContextCompat.checkSelfPermission(
        activity,
        Manifest.permission.READ_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED

    if (granted) return true

    activity.runOnUiThread {
        runCatching {
            activity.requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1102)
        }
    }
    return false
}

actual fun persistGalleryUriPermission(uri: String) {
    if (!uri.startsWith("content://", ignoreCase = true)) return
    val targetUri = runCatching { Uri.parse(uri) }.getOrNull() ?: return
    val resolver = AndroidApp.contentResolver

    runCatching {
        resolver.takePersistableUriPermission(
            targetUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }.recoverCatching {
        resolver.takePersistableUriPermission(targetUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

actual fun createFilePickerDialogSettings(title: String): FileKitDialogSettings =
    FileKitDialogSettings.createDefault()
