import com.alpha.showcase.common.networkfile.model.LocalFile
import com.alpha.showcase.common.ui.settings.composeFeedbackEmail
import io.github.mrjoechen.Once
import io.github.mrjoechen.initialise
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.exists
import io.github.vinceglb.filekit.extension
import io.github.vinceglb.filekit.isDirectory
import io.github.vinceglb.filekit.lastModified
import io.github.vinceglb.filekit.list
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.path
import io.github.vinceglb.filekit.size
import platform.Foundation.NSURL
import platform.UIKit.UIApplication

object IOSPlatform : ApplePlatform() {

    override val platform: PLATFORM_TYPE = PLATFORM_TYPE.Ios

    override fun composeEmail(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) =
        composeFeedbackEmail(draft, onResult)

    override fun openEmailApp(draft: EmailDraft, onResult: (EmailComposeResult) -> Unit) {
        val url = NSURL.URLWithString(draft.mailtoUri) ?: return onResult(EmailComposeResult.ExternalAppUnavailable)
        UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>()) { opened ->
            onResult(if (opened) EmailComposeResult.Handled else EmailComposeResult.ExternalAppUnavailable)
        }
    }

    override fun init() {
        Once.initialise()
    }

    override fun listFiles(path: String): List<LocalFile> =
        runCatching { listFiles(path, requireComplete = false) }.getOrDefault(emptyList())

    override fun listFilesForRefresh(path: String): List<LocalFile> = listFiles(path, requireComplete = true)

    private fun listFiles(path: String, requireComplete: Boolean): List<LocalFile> {
        if (path.isBlank()) {
            check(!requireComplete) { "Missing local directory path" }
            return emptyList()
        }

        val resolvedPath = if (path.startsWith("file://")) {
            NSURL.URLWithString(path)?.path ?: path
        } else {
            path
        }

        return PlatformFile(resolvedPath).list().map { file ->
            val isDirectory = if (requireComplete) {
                // FileKit also reports false from isDirectory() when a child is unavailable.
                check(file.exists()) { "Local directory entry unavailable" }
                file.isDirectory()
            } else {
                runCatching { file.isDirectory() }.getOrDefault(false)
            }
            LocalFile(
                path = file.path,
                fileName = file.name,
                isDirectory = isDirectory,
                size = if (isDirectory) 0L else runCatching { file.size() }.getOrDefault(0L),
                mimeType = file.extension,
                modTime = runCatching { file.lastModified().toString() }.getOrDefault(""),
            )
        }
    }
}

actual fun getPlatform(): Platform = IOSPlatform
// iOS authorization is asynchronous and is awaited by the native gallery picker after dialog dismissal.
actual fun ensureGalleryReadPermissionIfNeeded(): Boolean = true
actual fun persistGalleryUriPermission(uri: String) {}

actual fun createFilePickerDialogSettings(title: String): FileKitDialogSettings =
    FileKitDialogSettings.createDefault()
