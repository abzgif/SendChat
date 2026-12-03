package com.bytegif.sendchat.viewmodel

import com.bytegif.sendchat.data.file.FileManager
import com.bytegif.sendchat.domain.model.DevicePlatform
import com.bytegif.sendchat.platform.PlatformInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

const val DEFAULT_APP_VERSION = "1.1.8"

expect object AppVersion {
    val current: String
}

data class UpdateRelease(
    val version: String,
    val title: String,
    val notes: String,
    val asset: UpdateAsset
)

data class UpdateAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

sealed interface UpdateState {
    data object PlayStoreManaged : UpdateState
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val latestVersion: String) : UpdateState
    data class Available(val release: UpdateRelease) : UpdateState
    data class Downloading(val release: UpdateRelease, val progress: Float?) : UpdateState
    data class ReadyToInstall(val release: UpdateRelease, val filePath: String) : UpdateState
    data class Failed(val message: String) : UpdateState
}

class UpdateViewModel {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableState = MutableStateFlow<UpdateState>(
        if (PlatformInfo.platform == DevicePlatform.ANDROID || PlatformInfo.platform == DevicePlatform.IOS) {
            UpdateState.PlayStoreManaged
        } else {
            UpdateState.Idle
        }
    )
    val state: StateFlow<UpdateState> = mutableState.asStateFlow()

    private val httpClient by lazy {
        HttpClient(CIO) {
            followRedirects = true
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                requestTimeoutMillis = 60_000
                socketTimeoutMillis = 60_000
            }
        }
    }

    fun checkForUpdates() {
        if (PlatformInfo.platform == DevicePlatform.ANDROID || PlatformInfo.platform == DevicePlatform.IOS) {
            mutableState.value = UpdateState.PlayStoreManaged
            return
        }
        if (mutableState.value is UpdateState.Checking || mutableState.value is UpdateState.Downloading) return

        scope.launch {
            mutableState.value = UpdateState.Checking
            try {
                val release = withContext(Dispatchers.Default) { fetchLatestRelease() }
                if (compareVersions(release.tagName, AppVersion.current) <= 0) {
                    mutableState.value = UpdateState.UpToDate(release.tagName)
                } else {
                    val installer = selectInstaller(release.assets)
                        ?: error("Version ${release.tagName} is available, but its GitHub release has no installer for ${PlatformInfo.platform}.")

                    mutableState.value = UpdateState.Available(
                        UpdateRelease(
                            version = release.tagName,
                            title = release.name?.takeIf(String::isNotBlank) ?: "SendChat ${release.tagName}",
                            notes = release.body.orEmpty().trim(),
                            asset = UpdateAsset(installer.name, installer.downloadUrl, installer.size)
                        )
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.value = UpdateState.Failed(error.message ?: "Could not check GitHub for updates.")
            }
        }
    }

    fun downloadUpdate() {
        val available = mutableState.value as? UpdateState.Available ?: return
        scope.launch {
            mutableState.value = UpdateState.Downloading(available.release, null)
            try {
                val path = withContext(Dispatchers.Default) {
                    downloadInstaller(available.release) { progress ->
                        mutableState.value = UpdateState.Downloading(available.release, progress)
                    }
                }
                mutableState.value = UpdateState.ReadyToInstall(available.release, path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.value = UpdateState.Failed(error.message ?: "Could not download the update.")
            }
        }
    }

    fun installUpdate() {
        val ready = mutableState.value as? UpdateState.ReadyToInstall ?: return
        if (!FileManager.isRegularFile(ready.filePath)) {
            mutableState.value = UpdateState.Failed("The downloaded installer could not be found. Check for updates and download it again.")
            return
        }

        runCatching { PlatformInfo.openFileInDefaultApp(ready.filePath) }
            .onFailure { error ->
                mutableState.value = UpdateState.Failed(error.message ?: "Could not open the installer.")
            }
    }

    private suspend fun fetchLatestRelease(): GithubRelease {
        val response = httpClient.get(RELEASE_API_URL) {
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            header("User-Agent", "SendChat-Update-Checker")
        }
        val status = response.status
        if (status == HttpStatusCode.NotFound) {
            error("No published stable release was found on GitHub yet.")
        }
        if (status == HttpStatusCode.Forbidden) {
            error("GitHub temporarily limited update checks. Please try again later.")
        }
        if (status.value !in 200..299) {
            error("GitHub update check failed (HTTP ${status.value}). Please try again later.")
        }

        val json = response.bodyAsText()
        val release = releaseJson.decodeFromString<GithubRelease>(json)
        val version = release.tagName.removePrefix("v").removePrefix("V")
        if (versionParts(version).isEmpty()) error("The latest GitHub release has an invalid version tag.")
        return release.copy(tagName = version)
    }

    private fun selectInstaller(assets: List<GithubReleaseAsset>): GithubReleaseAsset? {
        val extensions = when (PlatformInfo.platform) {
            DevicePlatform.ANDROID -> emptyList()
            DevicePlatform.IOS -> emptyList()
            DevicePlatform.MACOS -> listOf("pkg", "dmg")
            DevicePlatform.WINDOWS -> listOf("msi", "exe")
            DevicePlatform.LINUX -> listOf("deb", "rpm")
            DevicePlatform.WEBPAGE -> emptyList()
            DevicePlatform.UNKNOWN -> emptyList()
        }

        return extensions.firstNotNullOfOrNull { extension ->
            assets.firstOrNull { it.name.substringAfterLast('.', "").equals(extension, ignoreCase = true) }
        }
    }

    private suspend fun downloadInstaller(release: UpdateRelease, onProgress: (Float?) -> Unit): String {
        val updatesDirectory = "${PlatformInfo.getDefaultDownloadDirectory()}/Updates"
        if (!FileManager.createDirectories(updatesDirectory)) {
            error("Could not create the SendChat Updates folder.")
        }

        val rawName = release.asset.name.substringAfterLast('/').substringAfterLast('\\')
        val safeAssetName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destination = "$updatesDirectory/SendChat-${release.version}-$safeAssetName"
        val temporary = "$destination.download"
        FileManager.deleteFile(temporary)

        try {
            val response = httpClient.get(release.asset.downloadUrl) {
                header("User-Agent", "SendChat-Update-Checker")
                header("Accept", "application/octet-stream")
            }
            if (response.status.value !in 200..299) {
                error("GitHub download failed (HTTP ${response.status.value}). Please try again.")
            }

            val totalBytes = response.contentLength()?.takeIf { it > 0L } ?: release.asset.sizeBytes
            val writer = FileManager.openFileWriter(temporary)
                ?: error("Could not open destination file for writing.")

            var downloadedBytes = 0L
            var lastReportedPercent = -1
            try {
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                while (!channel.isClosedForRead) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (count > 0) {
                        writer.write(buffer, 0, count)
                        downloadedBytes += count

                        val progress = if (totalBytes > 0L) {
                            (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
                        } else null
                        val percent = progress?.times(100f)?.toInt()
                        if (percent != null && percent != lastReportedPercent) {
                            lastReportedPercent = percent
                            onProgress(progress)
                        }
                    }
                }
                writer.flush()
            } finally {
                writer.close()
            }

            if (downloadedBytes == 0L) error("GitHub returned an empty installer.")
            if (release.asset.sizeBytes > 0L && downloadedBytes != release.asset.sizeBytes) {
                error("The installer download was incomplete. Please try again.")
            }
            if (FileManager.fileExists(destination) && !FileManager.deleteFile(destination)) {
                error("Could not replace the previous installer file.")
            }
            if (!FileManager.renameFile(temporary, destination)) {
                error("Could not save the downloaded installer.")
            }
            onProgress(1f)
            return destination
        } catch (error: Exception) {
            FileManager.deleteFile(temporary)
            throw error
        }
    }

    private fun compareVersions(first: String, second: String): Int {
        val firstParts = versionParts(first)
        val secondParts = versionParts(second)
        val partCount = maxOf(firstParts.size, secondParts.size)
        for (index in 0 until partCount) {
            val left = firstParts.getOrElse(index) { 0 }
            val right = secondParts.getOrElse(index) { 0 }
            if (left != right) return left.compareTo(right)
        }
        return 0
    }

    private fun versionParts(version: String): List<Int> = version
        .substringBefore('-')
        .split('.')
        .mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }

    @Serializable
    private data class GithubRelease(
        @SerialName("tag_name") val tagName: String,
        val name: String? = null,
        val body: String? = null,
        val assets: List<GithubReleaseAsset> = emptyList()
    )

    @Serializable
    private data class GithubReleaseAsset(
        val name: String,
        @SerialName("browser_download_url") val downloadUrl: String,
        val size: Long = 0L
    )

    private companion object {
        const val RELEASE_API_URL = "https://api.github.com/repos/abzgif/SendChat/releases/latest"
        val releaseJson = Json { ignoreUnknownKeys = true }
    }
}
