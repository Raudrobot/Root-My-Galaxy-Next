package dev.busung.s25uroot

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class UpdateInfo(
    val versionName: String,
    val apkUrl: String?,
    val releaseUrl: String,
    val sha256: String? = null,
    val isPrerelease: Boolean = false,
)

const val ROOT_MY_GALAXY_URL = "https://github.com/Raudrobot/Root-My-Galaxy-Next"

object AppUpdater {
    private const val GITHUB_API = "https://api.github.com/repos/Raudrobot/Root-My-Galaxy-Next"
    private const val RELEASES_PAGE = "$ROOT_MY_GALAXY_URL/releases/latest"

    suspend fun fetchLatestRelease(includePreReleases: Boolean = true): UpdateInfo? =
        withContext(Dispatchers.IO) {
            try {
                val endpoint = if (includePreReleases) {
                    "$GITHUB_API/releases?per_page=10"
                } else {
                    "$GITHUB_API/releases/latest"
                }
                val connection = URL(endpoint).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.setRequestProperty("User-Agent", "RootMyGalaxyNext/${BuildConfig.VERSION_NAME}")
                    connection.setRequestProperty("Accept", "application/vnd.github+json")
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 10_000
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext null
                    val body = connection.inputStream.bufferedReader().use { it.readText() }

                    val releaseJson = if (includePreReleases) {
                        val releases = JSONArray(body)
                        var picked: JSONObject? = null
                        for (i in 0 until releases.length()) {
                            val item = releases.getJSONObject(i)
                            if (item.optBoolean("draft", false)) continue
                            val assets = item.optJSONArray("assets")
                            val hasApk = assets != null && (0 until assets.length()).any { j ->
                                assets.getJSONObject(j).optString("name").endsWith(".apk")
                            }
                            if (hasApk) {
                                picked = item
                                break
                            }
                        }
                        picked ?: return@withContext null
                    } else {
                        JSONObject(body)
                    }

                    val tag = releaseJson.optString("tag_name").trim()
                    if (tag.isBlank()) return@withContext null
                    var apkUrl: String? = null
                    var sha256: String? = null
                    releaseJson.optJSONArray("assets")?.let { assets ->
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            if (asset.optString("name").endsWith(".apk")) {
                                apkUrl = asset.optString("browser_download_url").ifEmpty { null }
                                sha256 = asset.optString("digest")
                                    .removePrefix("sha256:")
                                    .trim()
                                    .lowercase()
                                    .ifEmpty { null }
                                break
                            }
                        }
                    }

                    UpdateInfo(
                        versionName = tag.removePrefix("v"),
                        apkUrl = apkUrl,
                        releaseUrl = releaseJson.optString("html_url").ifEmpty { RELEASES_PAGE },
                        sha256 = sha256,
                        isPrerelease = releaseJson.optBoolean("prerelease", false),
                    )
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                null
            }
        }

    fun getInstalledApkSha256(context: Context): String? {
        return try {
            val sourcePath = context.applicationInfo?.sourceDir ?: return null
            val apkFile = File(sourcePath)
            if (!apkFile.exists() || apkFile.length() == 0L) return null
            val digest = MessageDigest.getInstance("SHA-256")
            apkFile.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    fun isUpdateAvailable(
        context: Context,
        update: UpdateInfo,
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): Boolean {
        if (update.versionName.isEmpty()) return false

        val normalizedRemoteSha = update.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedRemoteSha != null) {
            val installedSha = getInstalledApkSha256(context)
            if (installedSha != null) {
                return !installedSha.equals(normalizedRemoteSha, ignoreCase = true)
            }
        }

        val latest = versionBase(update.versionName)
        val current = versionBase(currentVersion)
        if (latest == null || current == null) {
            return !currentVersion.contains(update.versionName)
        }
        return compareVersions(latest, current) > 0
    }

    internal fun versionBase(version: String): String? {
        val stripped = version.trim()
            .removePrefix("v")
            .substringBefore('+')
            .substringBefore('-')
        if (stripped.isEmpty()) return null
        val parts = stripped.split('.')
        if (parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        return stripped
    }

    internal fun compareVersions(latest: String, current: String): Int {
        val latestParts = latest.split('.').map { it.toIntOrNull() ?: 0 }
        val currentParts = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(latestParts.size, currentParts.size)) {
            val difference =
                (latestParts.getOrNull(index) ?: 0) - (currentParts.getOrNull(index) ?: 0)
            if (difference != 0) return difference
        }
        return 0
    }

    suspend fun downloadApk(
        context: Context,
        url: String,
        expectedSha256: String? = null,
        onProgress: (Float) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "update.apk")
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.setRequestProperty("User-Agent", "RootMyGalaxyNext/${BuildConfig.VERSION_NAME}")
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext null
                val total = connection.contentLengthLong
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                val digest = if (expectedSha256 != null) MessageDigest.getInstance("SHA-256") else null
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest?.update(buffer, 0, read)
                            downloaded += read
                            if (total > 0L) {
                                onProgress((downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                if (target.length() == 0L) {
                    target.delete()
                    return@withContext null
                }
                if (expectedSha256 != null && digest != null) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        target.delete()
                        return@withContext null
                    }
                }
                target
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            target.delete()
            null
        }
    }

    fun installApk(context: Context, apk: File): Boolean {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    fun openReleasesPage(context: Context) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)))
    }
}
