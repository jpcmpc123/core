package com.maxrave.media3.cache

import com.maxrave.common.NetworkCoordinator
import com.maxrave.domain.repository.OfflineArtworkKey
import com.maxrave.domain.repository.OfflineArtworkStore
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android persistent artwork store backed by `filesDir/offline_artwork`.
 *
 * Uses an in-memory [ConcurrentHashMap] key index loaded asynchronously so scroll/recomposition
 * misses cost O(1) memory lookups with zero disk `stat()` syscalls. Concurrent downloads for the
 * same canonical artwork identity are deduplicated and capped at 2 in-flight HTTP calls to avoid
 * contending with audio streaming.
 */
internal class AndroidOfflineArtworkStore(
    private val directory: File,
    private val httpClient: OkHttpClient,
    private val isOnline: () -> Boolean = { NetworkCoordinator.isOnline },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : OfflineArtworkStore {
    private val indexedKeys = ConcurrentHashMap.newKeySet<String>()
    private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()
    private val indexLoaded = AtomicBoolean(false)
    private val indexMutex = Mutex()
    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val indexScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    init {
        indexScope.launch {
            runCatching { ensureIndexLoaded() }
        }
    }

    override fun findFilePath(url: String): String? {
        val key = OfflineArtworkKey.storageFileKey(url) ?: return null
        if (indexLoaded.get()) {
            return if (key in indexedKeys) File(directory, "$key.img").absolutePath else null
        }
        val candidate = File(directory, "$key.img")
        return if (candidate.isFile && candidate.length() > 0L) {
            indexedKeys.add(key)
            candidate.absolutePath
        } else {
            null
        }
    }

    override suspend fun ensureCached(url: String): Boolean {
        val key = OfflineArtworkKey.storageFileKey(url) ?: return false
        ensureIndexLoaded()
        if (key in indexedKeys) return true
        if (!isOnline()) return false
        if (!inFlightKeys.add(key)) return false
        return try {
            downloadSemaphore.withPermit {
                if (key in indexedKeys) return@withPermit true
                if (!isOnline()) return@withPermit false
                val downloadUrl = OfflineArtworkKey.sizedDownloadUrl(url) ?: return@withPermit false
                val bytes =
                    fetchImageBytes(downloadUrl)
                        ?: run {
                            if (downloadUrl.contains("i.ytimg.com", ignoreCase = true) &&
                                downloadUrl.contains("maxresdefault.jpg")
                            ) {
                                fetchImageBytes(downloadUrl.replace("maxresdefault.jpg", "hqdefault.jpg"))
                            } else {
                                null
                            }
                        }
                        ?: return@withPermit false
                writeAtomically(key, bytes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Logger.d(TAG, "Failed to persist artwork for $url: ${e::class.simpleName}: ${e.message}")
            false
        } finally {
            inFlightKeys.remove(key)
        }
    }

    override suspend fun tryPromoteBytes(
        url: String,
        bytes: ByteArray,
    ): Boolean {
        if (bytes.size > MAX_ARTWORK_BYTES || !OfflineArtworkKey.isValidImageBytes(bytes)) return false
        val key = OfflineArtworkKey.storageFileKey(url) ?: return false
        ensureIndexLoaded()
        if (key in indexedKeys) return true
        return writeAtomically(key, bytes)
    }

    override suspend fun pruneOrphans(activeUrls: Set<String>): Int {
        ensureIndexLoaded()
        val activeKeys = activeUrls.mapNotNullTo(HashSet(activeUrls.size)) { OfflineArtworkKey.storageFileKey(it) }
        return withContext(ioDispatcher) {
            val files = directory.listFiles() ?: return@withContext 0
            var removed = 0
            for (file in files) {
                val name = file.name
                if (name.endsWith(".img")) {
                    val key = name.removeSuffix(".img")
                    if (key !in activeKeys && key !in inFlightKeys) {
                        if (file.delete()) {
                            indexedKeys.remove(key)
                            removed++
                        }
                    }
                } else if (name.endsWith(".tmp")) {
                    val key = name.removeSuffix(".tmp")
                    if (key !in inFlightKeys) {
                        file.delete()
                    }
                }
            }
            removed
        }
    }

    override suspend fun totalSizeBytes(): Long =
        withContext(ioDispatcher) {
            val files = directory.listFiles() ?: return@withContext 0L
            var total = 0L
            for (file in files) {
                if (file.isFile) {
                    total += file.length()
                }
            }
            total
        }

    private suspend fun ensureIndexLoaded() {
        if (indexLoaded.get()) return
        indexMutex.withLock {
            if (indexLoaded.get()) return
            withContext(ioDispatcher) {
                if (!directory.exists()) {
                    directory.mkdirs()
                }
                val files = directory.listFiles()
                if (files != null) {
                    for (file in files) {
                        val name = file.name
                        when {
                            name.endsWith(".img") && file.isFile && file.length() > 0L -> {
                                indexedKeys.add(name.removeSuffix(".img"))
                            }
                            name.endsWith(".img") && file.isFile -> {
                                file.delete()
                            }
                            name.endsWith(".tmp") && file.isFile -> {
                                val key = name.removeSuffix(".tmp")
                                if (key !in inFlightKeys) {
                                    file.delete()
                                }
                            }
                        }
                    }
                }
                indexLoaded.set(true)
            }
        }
    }

    private suspend fun fetchImageBytes(url: String): ByteArray? =
        withContext(ioDispatcher) {
            val request = Request.Builder().url(url).get().build()
            try {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Logger.d(TAG, "Artwork HTTP ${response.code} for $url")
                        return@withContext null
                    }
                    val body = response.body ?: return@withContext null
                    val declaredLength = body.contentLength()
                    if (declaredLength > MAX_ARTWORK_BYTES) {
                        Logger.d(TAG, "Artwork too large ($declaredLength bytes) for $url")
                        return@withContext null
                    }
                    val out = ByteArrayOutputStream(if (declaredLength in 1..MAX_ARTWORK_BYTES) declaredLength.toInt() else 64 * 1024)
                    val buffer = ByteArray(16 * 1024)
                    body.byteStream().use { stream ->
                        while (true) {
                            val read = stream.read(buffer)
                            if (read == -1) break
                            if (out.size() + read > MAX_ARTWORK_BYTES) {
                                Logger.d(TAG, "Artwork exceeded max size while reading $url")
                                return@withContext null
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    val bytes = out.toByteArray()
                    if (OfflineArtworkKey.isValidImageBytes(bytes)) bytes else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.d(TAG, "Artwork fetch failed for $url: ${e::class.simpleName}: ${e.message}")
                null
            }
        }

    private suspend fun writeAtomically(
        key: String,
        bytes: ByteArray,
    ): Boolean =
        withContext(ioDispatcher) {
            if (!directory.exists()) {
                directory.mkdirs()
            }
            val tmpFile = File(directory, "$key.tmp")
            val targetFile = File(directory, "$key.img")
            try {
                tmpFile.outputStream().use { it.write(bytes) }
                if (targetFile.exists() && !targetFile.delete()) {
                    tmpFile.delete()
                    return@withContext targetFile.isFile && targetFile.length() > 0L
                }
                if (!tmpFile.renameTo(targetFile)) {
                    // Fallback copy if atomic rename fails on an edge filesystem.
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                indexedKeys.add(key)
                true
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (e: Throwable) {
                tmpFile.delete()
                Logger.d(TAG, "Failed to write artwork $key: ${e::class.simpleName}: ${e.message}")
                false
            }
        }

    companion object {
        private const val TAG = "OfflineArtworkStore"
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        internal const val MAX_ARTWORK_BYTES = 5 * 1024 * 1024
    }
}
