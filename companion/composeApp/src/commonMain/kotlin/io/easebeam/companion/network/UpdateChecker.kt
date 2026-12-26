package io.easebeam.companion.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ReleaseInfo(
    @SerialName("tag_name") val tagName: String,
    val name: String = "",
    @SerialName("html_url") val htmlUrl: String = UpdateChecker.RELEASES_PAGE_URL,
    val body: String = "",
    val prerelease: Boolean = false,
)

data class UpdateCheckResult(
    val latest: ReleaseInfo,
    val currentVersion: String,
    val hasUpdate: Boolean,
    val usedMirror: Boolean,
)

/**
 * 手动检查 GitHub 最新版本（支持备用国内镜像前缀，零后台轮询、零遥测）。
 *
 * 电视端 `:tv` 严守零外联红线，因此统一由配套遥控 App 按用户主动点击触发检查，
 * 并仅跳转官方 Releases 页面查看/下载（兼容 store 变体应用商店合规要求）。
 */
class UpdateChecker(
    private val http: HttpClient = HttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = 8_000L
            connectTimeoutMillis = 5_000L
            socketTimeoutMillis = 8_000L
        }
    },
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkLatest(
        currentVersion: String,
        mirrorPrefix: String = DEFAULT_MIRROR_PREFIX,
    ): Result<UpdateCheckResult> {
        val candidates = buildEndpointCandidates(mirrorPrefix)
        var lastError: Throwable? = null
        for ((index, url) in candidates.withIndex()) {
            val attempt = runCatching {
                val resp = http.get(url) {
                    header("Accept", "application/vnd.github+json")
                    header("User-Agent", "EaseBeam-Companion/$currentVersion")
                }
                if (resp.status.value !in 200..299) {
                    error("HTTP ${resp.status.value}")
                }
                val info = json.decodeFromString<ReleaseInfo>(resp.bodyAsText())
                UpdateCheckResult(
                    latest = info,
                    currentVersion = currentVersion,
                    hasUpdate = isNewerVersion(info.tagName, currentVersion),
                    usedMirror = index > 0,
                )
            }
            if (attempt.isSuccess) return attempt
            lastError = attempt.exceptionOrNull()
        }
        return Result.failure(lastError ?: IllegalStateException("检查更新失败"))
    }

    companion object {
        const val CURRENT_VERSION = "1.1.1"
        const val GITHUB_API_URL = "https://api.github.com/repos/Mrpora/EaseBeam/releases/latest"
        const val RELEASES_PAGE_URL = "https://github.com/Mrpora/EaseBeam/releases"
        const val DEFAULT_MIRROR_PREFIX = "https://ghfast.top/"

        /** 构建主源（GitHub 官方 API）+ 备用国内镜像端点列表。 */
        fun buildEndpointCandidates(mirrorPrefix: String): List<String> {
            val out = mutableListOf(GITHUB_API_URL)
            val clean = mirrorPrefix.trim()
            if (clean.startsWith("https://")) {
                val normalized = if (clean.endsWith("/")) clean else "$clean/"
                out.add("$normalized$GITHUB_API_URL")
            }
            return out
        }

        /** 语义化版本号比较：仅当 [remoteTag] 严格高于 [localVersion] 时返回 true。 */
        fun isNewerVersion(remoteTag: String, localVersion: String): Boolean {
            val r = parseSemver(remoteTag) ?: return false
            val l = parseSemver(localVersion) ?: return false
            val max = maxOf(r.size, l.size)
            for (i in 0 until max) {
                val rv = r.getOrElse(i) { 0 }
                val lv = l.getOrElse(i) { 0 }
                if (rv != lv) return rv > lv
            }
            return false
        }

        private fun parseSemver(raw: String): List<Int>? {
            val cleaned = raw.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-').substringBefore('+')
            if (cleaned.isEmpty()) return null
            val parts = cleaned.split('.')
            return parts.map { it.toIntOrNull() ?: return null }
        }
    }
}
