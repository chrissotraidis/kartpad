package dev.kartpad.android

import android.system.ErrnoException
import android.system.Os
import java.io.File

/** Reads Android filesystem identity/capacity and delegates policy to the pure evaluator. */
internal object RetroRewindSpaceProbe {
    fun check(filesDirectory: File, cacheDirectory: File, importing: Boolean = false): RetroRewindSpacePreflight.Result =
        try {
            val sameStore =
                Os.stat(filesDirectory.absolutePath).st_dev ==
                    Os.stat(cacheDirectory.absolutePath).st_dev
            RetroRewindSpacePreflight.evaluate(
                filesDirectory.usableSpace,
                cacheDirectory.usableSpace,
                sameStore,
                RetroRewindRelease.ARCHIVE_BYTES + RetroRewindRelease.UPDATE_BYTES,
                RetroRewindRelease.MAXIMUM_EXPANDED_BYTES + RetroRewindRelease.UPDATE_MAXIMUM_EXPANDED_BYTES,
                if (importing) 0L else RetroRewindArchiveDownload.reusableBytes(cacheDirectory.toPath()),
            )
        } catch (_: ErrnoException) {
            RetroRewindSpacePreflight.probeFailed()
        }
}
