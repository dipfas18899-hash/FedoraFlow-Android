package org.fedoraflow.app.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList()
)

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val downloadUrl: String = "",
    val size: Long = 0L
)

/**
 * Fetches latest release metadata from GitHub Releases API without heavy HTTP dependencies.
 */
class GitHubUpdateClient(
    private val repository: String,
    private val currentVersion: String,
    private val preferDebugSigned: Boolean
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchLatestUpdate(): Result<AvailableUpdate?> = withContext(Dispatchers.IO) {
        runCatching {
            val endpoint = "https://api.github.com/repos/$repository/releases/latest"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "FedoraFlow-Android/$currentVersion")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@runCatching null
                }
                if (code !in 200..299) {
                    throw IOException("GitHub API returned HTTP $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseReleaseIfNewer(body)
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun parseReleaseIfNewer(rawJson: String): AvailableUpdate? {
        val dto = json.decodeFromString(GitHubReleaseDto.serializer(), rawJson)
        if (dto.draft || dto.prerelease) return null
        val parsed = SemVer.parseOrNull(dto.tagName) ?: return null
        if (!SemVer.isNewer(dto.tagName, currentVersion)) return null

        val mappedAssets = dto.assets
            .filter { it.name.isNotBlank() && it.downloadUrl.startsWith("https://") }
            .map { ReleaseAssetInfo(name = it.name, downloadUrl = it.downloadUrl, sizeBytes = it.size) }

        val bestApk = UpdateAssetSelector.selectBestApk(mappedAssets, preferDebugSigned)
            ?: return null

        return AvailableUpdate(
            tagName = dto.tagName,
            versionName = parsed.toString(),
            releaseName = dto.name.ifBlank { "FedoraFlow ${dto.tagName}" },
            changelog = dto.body.ifBlank { "Bug fixes and stability improvements." },
            releasePageUrl = dto.htmlUrl.ifBlank { "https://github.com/$repository/releases/latest" },
            apkAsset = bestApk
        )
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 15_000
    }
}
