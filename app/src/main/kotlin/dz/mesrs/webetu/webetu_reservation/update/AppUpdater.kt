package dz.mesrs.webetu.webetu_reservation.update

import dz.mesrs.webetu.webetu_reservation.network.HttpTransport
import dz.mesrs.webetu.webetu_reservation.network.UrlConnectionHttpTransport
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseInfo(
    val tagName: String,
    val version: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?,
    val apkFileName: String?,
    val apkSizeBytes: Long,
    val expectedSha256: String?,
    val releaseNotes: String
)

class AppUpdater(
    private val transport: HttpTransport = UrlConnectionHttpTransport()
) {
    fun checkForUpdate(currentVersion: String): ReleaseInfo? {
        val headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "WebEtuResto-Updater/$currentVersion"
        )
        val resp = transport.execute("GET", GITHUB_LATEST_RELEASE_URL, headers, null, 12_000)
        if (resp.statusCode !in 200..299) {
            throw IOException("GitHub API HTTP ${resp.statusCode}")
        }
        if (resp.body.isBlank()) {
            return null
        }
        val info = parseReleaseJson(resp.body) ?: return null
        return if (isVersionNewer(info.version, currentVersion)) info else null
    }

    fun downloadAndVerifyApk(
        release: ReleaseInfo,
        destFile: File,
        onProgress: (Int) -> Unit
    ): File {
        val urlStr = release.apkDownloadUrl?.takeIf { it.startsWith("https://") }
            ?: throw IllegalStateException("Aucun fichier APK dans cette version.")

        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")
        if (tempFile.exists()) tempFile.delete()
        if (destFile.exists()) destFile.delete()

        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("User-Agent", "WebEtuResto-Updater")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Téléchargement impossible (HTTP $code)")
            }
            val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            var downloaded = 0L
            var lastReportedPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val expected = release.expectedSha256
            if (expected != null && !actualSha.equals(expected, ignoreCase = true)) {
                tempFile.delete()
                throw SecurityException(
                    "Vérification SHA-256 échouée : fichier corrompu ou modifié."
                )
            }

            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            return destFile
        } catch (t: Throwable) {
            tempFile.delete()
            destFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/fuih/webetu-apk/releases/latest"
        const val GITHUB_RELEASES_FALLBACK_URL = "https://github.com/fuih/webetu-apk/releases/latest"

        fun parseReleaseJson(jsonStr: String): ReleaseInfo? {
            val json = try {
                JSONObject(jsonStr)
            } catch (_: Exception) {
                return null
            }
            val tagName = json.optString("tag_name", "").trim()
            if (tagName.isEmpty()) return null

            val cleanVersion = tagName.removePrefix("v").removePrefix("V")
            val releaseUrl = json.optString("html_url", GITHUB_RELEASES_FALLBACK_URL)
                .ifEmpty { GITHUB_RELEASES_FALLBACK_URL }
            val releaseNotes = json.optString("body", "").trim()

            val assets = json.optJSONArray("assets")
            var chosenUrl: String? = null
            var chosenName: String? = null
            var chosenSize = 0L
            var chosenSha256: String? = null

            if (assets != null) {
                val apkCandidates = ArrayList<JSONObject>()
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkCandidates.add(asset)
                    }
                }
                // Prefer a single universal APK if multiple assets were attached
                val best = apkCandidates.firstOrNull {
                    val low = it.optString("name", "").lowercase()
                    !low.contains("arm64") && !low.contains("armeabi") && !low.contains("x86")
                } ?: apkCandidates.firstOrNull()

                if (best != null) {
                    chosenUrl = best.optString("browser_download_url", "").ifEmpty { null }
                    chosenName = best.optString("name", "").ifEmpty { null }
                    chosenSize = best.optLong("size", 0L)
                    chosenSha256 = parseSha256Digest(best.optString("digest", ""))
                }
            }

            return ReleaseInfo(
                tagName = tagName,
                version = cleanVersion,
                releaseUrl = releaseUrl,
                apkDownloadUrl = chosenUrl,
                apkFileName = chosenName,
                apkSizeBytes = chosenSize,
                expectedSha256 = chosenSha256,
                releaseNotes = releaseNotes
            )
        }

        fun parseSha256Digest(rawDigest: String?): String? {
            if (rawDigest.isNullOrBlank()) return null
            val cleaned = rawDigest.trim()
                .removePrefix("sha256:")
                .removePrefix("SHA256:")
                .lowercase()
            return if (cleaned.length == 64 && cleaned.all { it in '0'..'9' || it in 'a'..'f' }) {
                cleaned
            } else {
                null
            }
        }

        fun isVersionNewer(remoteVersion: String, currentVersion: String): Boolean {
            val remoteParts = parseSemVer(remoteVersion)
            val currentParts = parseSemVer(currentVersion)
            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val r = remoteParts.getOrElse(i) { 0 }
                val c = currentParts.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }
            return false
        }

        private fun parseSemVer(version: String): List<Int> {
            val core = version.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore("+")
                .substringBefore("-")
            if (core.isEmpty()) return emptyList()
            return core.split(".").map { seg -> seg.toIntOrNull() ?: 0 }
        }

        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        fun verifySha256(file: File, expectedHex: String): Boolean {
            val normalizedExpected = parseSha256Digest(expectedHex) ?: return false
            if (!file.exists()) return false
            return computeSha256(file).equals(normalizedExpected, ignoreCase = true)
        }
    }
}
