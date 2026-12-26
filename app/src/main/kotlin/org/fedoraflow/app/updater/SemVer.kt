package org.fedoraflow.app.updater

import kotlinx.serialization.Serializable

/**
 * Strict Semantic Versioning (MAJOR.MINOR.PATCH[-prerelease]) parser and comparator.
 */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        val majorCmp = major.compareTo(other.major)
        if (majorCmp != 0) return majorCmp
        val minorCmp = minor.compareTo(other.minor)
        if (minorCmp != 0) return minorCmp
        val patchCmp = patch.compareTo(other.patch)
        if (patchCmp != 0) return patchCmp

        // Stable release > pre-release with same numeric tuple.
        return when {
            preRelease == null && other.preRelease == null -> 0
            preRelease == null -> 1
            other.preRelease == null -> -1
            else -> comparePreRelease(preRelease, other.preRelease)
        }
    }

    override fun toString(): String = buildString {
        append(major).append('.').append(minor).append('.').append(patch)
        if (!preRelease.isNullOrEmpty()) {
            append('-').append(preRelease)
        }
    }

    companion object {
        private val SEMVER_REGEX = Regex(
            pattern = """^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$"""
        )

        fun parseOrNull(raw: String?): SemVer? {
            if (raw.isNullOrBlank()) return null
            val match = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
            return SemVer(major, minor, patch, pre)
        }

        fun isNewer(candidateTag: String, currentVersion: String): Boolean {
            val candidate = parseOrNull(candidateTag) ?: return false
            val current = parseOrNull(currentVersion) ?: return false
            return candidate > current
        }

        private fun comparePreRelease(a: String, b: String): Int {
            val aParts = a.split('.')
            val bParts = b.split('.')
            val max = maxOf(aParts.size, bParts.size)
            for (i in 0 until max) {
                val ap = aParts.getOrNull(i) ?: return -1
                val bp = bParts.getOrNull(i) ?: return 1
                if (ap == bp) continue
                val an = ap.toIntOrNull()
                val bn = bp.toIntOrNull()
                return when {
                    an != null && bn != null -> an.compareTo(bn)
                    an != null -> -1
                    bn != null -> 1
                    else -> ap.compareTo(bp)
                }
            }
            return 0
        }
    }
}

@Serializable
data class ReleaseAssetInfo(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L
)

@Serializable
data class AvailableUpdate(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val changelog: String,
    val releasePageUrl: String,
    val apkAsset: ReleaseAssetInfo
)

object UpdateAssetSelector {
    /**
     * Picks the best installable APK asset from a GitHub release.
     * When [preferDebugSigned] is true (standard sideloaded debug builds), prioritizes
     * `*-debug.apk` so Android's signature check succeeds smoothly in-place.
     */
    fun selectBestApk(
        assets: List<ReleaseAssetInfo>,
        preferDebugSigned: Boolean
    ): ReleaseAssetInfo? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null

        val arm64Apks = apks.filterNot {
            it.name.contains("x86", ignoreCase = true) ||
                it.name.contains("armeabi", ignoreCase = true)
        }.ifEmpty { apks }

        if (preferDebugSigned) {
            return arm64Apks.firstOrNull { it.name.contains("debug", ignoreCase = true) }
                ?: arm64Apks.first()
        }
        return arm64Apks.firstOrNull {
            it.name.contains("release", ignoreCase = true) &&
                !it.name.contains("unsigned", ignoreCase = true)
        }
            ?: arm64Apks.firstOrNull { it.name.contains("debug", ignoreCase = true) }
            ?: arm64Apks.first()
    }
}
