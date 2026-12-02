package tachiyomi.domain.release.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.release.model.Release
import tachiyomi.domain.release.service.ReleaseService

@Inject
class GetApplicationRelease(
    private val service: ReleaseService,
) {
    suspend fun await(arguments: Arguments): Result {
        val release = service.latest(arguments) ?: return Result.NoNewUpdate

        // Check if latest version is different from current version
        val isNewVersion = isNewVersion(
            arguments.isNightly,
            arguments.commitCount,
            arguments.versionName,
            release.version,
        )
        return when {
            isNewVersion -> Result.NewUpdate(release)
            else -> Result.NoNewUpdate
        }
    }

    private fun isNewVersion(
        isNightly: Boolean,
        commitCount: Int,
        versionName: String,
        versionTag: String,
    ): Boolean {
        return if (isNightly) {
            // Nightly builds: based on releases in "mihonapp/mihon-preview" repo
            // tagged as something like "r1234"
            val newVersion = versionTag.replace("[^\\d.]".toRegex(), "")
            newVersion.toInt() > commitCount
        } else {
            // Strip optional "-<commitCount>" or pre-release suffix before comparing SemVer segments
            // so debug/fork builds like "0.21.3-8278" don't collapse into "0.21.38278".
            val newBase = versionTag.substringBefore("-").replace("[^\\d.]".toRegex(), "")
            val oldBase = versionName.substringBefore("-").replace("[^\\d.]".toRegex(), "")

            val newSemVer = newBase.split(".").mapNotNull { it.toIntOrNull() }
            val oldSemVer = oldBase.split(".").mapNotNull { it.toIntOrNull() }
            val maxLen = maxOf(newSemVer.size, oldSemVer.size)

            for (index in 0 until maxLen) {
                val newPart = newSemVer.getOrElse(index) { 0 }
                val oldPart = oldSemVer.getOrElse(index) { 0 }
                if (newPart > oldPart) return true
                if (newPart < oldPart) return false
            }

            // If base SemVer matches and the release tag carries a numeric build suffix
            // (e.g. "v0.21.3-8290"), compare it against the installed build suffix or commitCount.
            val newBuildNumber = versionTag.substringAfter("-", "").toIntOrNull()
            if (newBuildNumber != null) {
                val oldBuildNumber = versionName.substringAfter("-", "").toIntOrNull() ?: commitCount
                return newBuildNumber > oldBuildNumber
            }

            false
        }
    }

    data class Arguments(
        val isFoss: Boolean,
        val isNightly: Boolean,
        val commitCount: Int,
        val versionName: String,
        val repository: String,
        val forceCheck: Boolean = false,
    )

    sealed interface Result {
        data class NewUpdate(val release: Release) : Result
        data object NoNewUpdate : Result
        data object OsTooOld : Result
    }
}
