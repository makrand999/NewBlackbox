package top.niunaijun.blackboxa.update

internal data class UpdateRelease(val fileName: String, val size: Long, val versionName: String) {
    companion object {
        private val apkFile = Regex("""BlackBox_([0-9]+\.[0-9]+\.[0-9]+)_universal-(debug|release)\.apk""")
        private val versionPattern = Regex("""([0-9]+)\.([0-9]+)\.([0-9]+)""")
        private const val MAX_APK_BYTES = 250L * 1024 * 1024

        fun latest(
            files: Sequence<Pair<String, Long>>,
            installedVersion: String,
            debuggable: Boolean
        ): UpdateRelease? {
            val installed = version(installedVersion) ?: return null
            val buildType = if (debuggable) "debug" else "release"
            return files.mapNotNull { (name, size) ->
                val match = apkFile.matchEntire(name) ?: return@mapNotNull null
                if (match.groupValues[2] != buildType || size !in 1..MAX_APK_BYTES) {
                    return@mapNotNull null
                }
                val versionName = match.groupValues[1]
                val candidate = version(versionName) ?: return@mapNotNull null
                if (candidate > installed) candidate to UpdateRelease(name, size, versionName) else null
            }.maxByOrNull { it.first }?.second
        }

        private fun version(name: String): Version? {
            val match = versionPattern.matchEntire(name) ?: return null
            val (major, minor, patch) = match.destructured
            return Version(
                major.toIntOrNull() ?: return null,
                minor.toIntOrNull() ?: return null,
                patch.toIntOrNull() ?: return null
            )
        }
    }

    private data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int =
            compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    }
}
