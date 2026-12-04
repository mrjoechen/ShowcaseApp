package com.alpha.showcase.common.storage

import AndroidApp
import io.github.xxfast.kstore.KStore
import io.github.xxfast.kstore.file.storeOf
import kotlinx.io.files.Path
import kotlinx.serialization.Serializable
import java.io.File

class AndroidObjectStore<T : @Serializable Any>(private val kstore: KStore<T>) : ObjectStore<T> {

	override suspend fun set(value: T) {
		kstore.set(value)
	}

	override suspend fun delete() {
		kstore.delete()
	}

	override suspend fun get(): T? {
		return kstore.get()
	}
}

@PublishedApi
internal fun resolveObjectStorePath(key: String, durability: StoreDurability): Path {
	val targetDir = when (durability) {
		// Persistent stores (sources, settings, preferences) MUST live in filesDir, not cacheDir,
		// otherwise Android's installd cache purger deletes them whenever image/video cache exceeds quota.
		StoreDurability.Persistent -> File(AndroidApp.filesDir, "store").apply { mkdirs() }
		StoreDurability.Cache -> AndroidApp.cacheDir!!
	}
	val targetFile = File(targetDir, "$key.json")
	if (durability == StoreDurability.Persistent && !targetFile.exists()) {
		val legacyFile = File(AndroidApp.cacheDir!!, "$key.json")
		if (legacyFile.exists() && legacyFile.length() > 0L) {
			runCatching {
				legacyFile.copyTo(targetFile, overwrite = true)
			}
		}
	}
	return Path(targetFile.absolutePath)
}

actual inline fun <reified T : @Serializable Any> objectStoreOf(key: String, durability: StoreDurability): ObjectStore<T> {
	return AndroidObjectStore(storeOf(resolveObjectStorePath(key, durability)))
}
