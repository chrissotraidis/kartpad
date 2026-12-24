package dev.kartpad.android

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Explicit local export, available even when the game cannot finish booting. */
internal object KartPadDiagnosticExport {
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024
    private const val MAX_FILES = 12
    private const val HEADER_BYTES = 16 * 1024
    private const val DRAW_SELF_CHECK = "KartPad draw self-check:"
    private val ANDROID_APP_DATA_PATH = Regex("""/data/(?:user/\d+|data)/[^\s/'"()]+""")

    /** Replaces app-private filesystem paths with stable placeholders in exported text logs. */
    internal fun redactPaths(context: Context, text: String): String {
        if (text.isEmpty()) return text
        var redacted = text
        fun replaceDir(dir: File?, placeholder: String) {
            if (dir == null) return
            val absolute = runCatching { dir.absolutePath }.getOrNull()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            val canonical = runCatching { dir.canonicalPath }.getOrNull()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            if (absolute != null && absolute in redacted) {
                redacted = redacted.replace(absolute, placeholder)
            }
            if (canonical != null && canonical != absolute && canonical in redacted) {
                redacted = redacted.replace(canonical, placeholder)
            }
        }
        replaceDir(context.filesDir, "<app-files>")
        val cacheDir = runCatching {
            context.javaClass.getMethod("getCacheDir").invoke(context) as? File
        }.getOrNull()
        replaceDir(cacheDir, "<app-cache>")
        val dataDir = runCatching {
            context.javaClass.getMethod("getDataDir").invoke(context) as? File
        }.getOrNull()
        replaceDir(dataDir, "<app-data>")
        if ("/data/" in redacted) {
            redacted = ANDROID_APP_DATA_PATH.replace(redacted, "<app-data>")
        }
        return redacted
    }

    data class Session(val id: String, val modified: Long, val profile: String?) {
        val profileLabel: String get() = when (profile) {
            "base" -> "Original Mario Kart Wii"
            "retro_rewind" -> "Retro Rewind"
            else -> "Profile unavailable"
        }
    }

    // The runtime creates its directory before choosing the game profile, so
    // even a Retro Rewind session can have a base_ directory name. Use only the
    // selected console's startup header, which exports also retain.
    private fun sessionProfile(console: File): String? = runCatching {
        RandomAccessFile(console, "r").use { input ->
            val size = input.length()
            val bytes = ByteArray(minOf(size, HEADER_BYTES.toLong()).toInt())
            input.readFully(bytes)
            val header = bytes.toString(Charsets.UTF_8)
            val completeLines = if (size > bytes.size) header.substringBeforeLast('\n', "") else header
            completeLines.lineSequence().firstNotNullOfOrNull { line ->
                when (line.removeSuffix("\r")) {
                    "[runtime] Selected translated function profile 'base'" -> "base"
                    "[runtime] Selected translated function profile 'retro_rewind'" -> "retro_rewind"
                    else -> null
                }
            }
        }
    }.getOrNull()

    private fun logsRoot(context: Context): File {
        val root = File(context.filesDir.canonicalFile, "KartPad/Logs")
        require(root.absoluteFile == root.canonicalFile) { "The log directory must not be a symbolic link." }
        return root
    }

    fun sessions(context: Context): List<Session> {
        val root = logsRoot(context)
        return root.listFiles().orEmpty().filter { directory ->
            directory.isDirectory && directory.absoluteFile == directory.canonicalFile &&
                File(directory, "console.log").let { it.isFile && it.absoluteFile == it.canonicalFile }
        }.map {
            val console = File(it, "console.log")
            Session(it.name, console.lastModified(), sessionProfile(console))
        }
            .sortedByDescending { it.modified }
    }

    // Root journal can contain several processes/sessions; never silently label
    // it as the selected session. Only a bounded tail of this allowlisted file.
    private fun healthEvidence(context: Context, root: File): ByteArray = runCatching {
        val file = File(root, "android-health.log")
        if (!file.isFile || file.absoluteFile != file.canonicalFile)
            return@runCatching "Health journal unavailable.\n".toByteArray()
        RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            val count = minOf(size, 256L * 1024).toInt()
            val omitted = size - count
            input.seek(omitted)
            val data = ByteArray(count)
            var read = 0
            // The writer can reset this journal when full. A short read must
            // not prevent exporting the session and OS crash evidence.
            while (read < count) {
                val n = input.read(data, read, count - read)
                if (n <= 0) break
                read += n
            }
            val text = redactPaths(context, String(data, 0, read, Charsets.UTF_8))
            ("Health history: match pid/unix_ms to the selected session; older entries may lack them. Earlier bytes omitted=$omitted; concurrent reset=${read < count}; first line may be partial.\n" + text).toByteArray(Charsets.UTF_8)
        }
    }.getOrElse { "Health journal unavailable; session and OS evidence retained.\n".toByteArray() }

    /** The session's last draw self-check line, shown first because a long console's middle is cut. */
    private fun drawSelfCheck(context: Context, directory: File?): String = runCatching {
        val console = directory?.let { File(it, "console.log") }
        if (console == null || !console.isFile || console.absoluteFile != console.canonicalFile) return@runCatching null
        var last: String? = null
        console.useLines { lines -> lines.forEach { if (it.contains(DRAW_SELF_CHECK)) last = it.substringAfter(DRAW_SELF_CHECK).trim() } }
        last?.let { redactPaths(context, it) }
    }.getOrNull() ?: "not run in this session"

    /** Selected runtime session plus labelled OS/health history; never saves or identity files. */
    fun writeText(context: Context, destination: Uri, sessionId: String?) {
        val root = logsRoot(context)
        val session = if (sessionId == null) null else sessions(context).firstOrNull { it.id == sessionId }
            ?: error("The selected game session is no longer available. Choose it again.")
        val directory = session?.let { File(root, it.id) }
        val files = directory?.listFiles().orEmpty().filter {
            it.isFile && it.absoluteFile == it.canonicalFile &&
                (it.name == "console.log" || (it.name.startsWith("crash_") && it.extension == "txt"))
        }.sortedWith(compareByDescending<File> { it.name == "console.log" }.thenByDescending { it.lastModified() })
            .take(MAX_FILES)
        val output = context.contentResolver.openOutputStream(destination, "w")
            ?: error("The chosen destination could not be opened.")
        output.buffered().use { out ->
            out.write(buildString {
                appendLine("KartPad diagnostic log — modified WiiCompiled build")
                appendLine("Review before attaching on GitHub. Nothing was uploaded.")
                appendLine("Export-time app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("Export-time device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; API ${android.os.Build.VERSION.SDK_INT}")
                appendLine("Selected session: ${session?.id ?: "no runtime session"}; console last written (Unix ms): ${session?.modified ?: "unavailable"}")
                appendLine("Selected session profile: ${session?.profileLabel ?: "unavailable"}")
                appendLine("Draw self-check: ${drawSelfCheck(context, directory)}")
                appendLine("Older session version must be read from its console header; otherwise unknown.")
                appendLine("OS exit history below may cover other sessions; match timestamp and recorded build/profile. Session text is capped at 256 KiB per file.")
            }.toByteArray())
            out.write("\n--- process-exits.json (recent OS history, not automatic session attribution) ---\n".toByteArray())
            out.write(redactPaths(context, KartPadExitDiagnostics.snapshot(context)).toByteArray(Charsets.UTF_8))
            out.write("\n--- Native crash frames (recent OS history; match timestamp) ---\n".toByteArray())
            out.write(redactPaths(context, KartPadExitTraces.summary(context)).toByteArray(Charsets.UTF_8))
            out.write("\n--- Recent health history (not automatic session attribution) ---\n".toByteArray())
            out.write(healthEvidence(context, root))
            for (file in files) {
                out.write("\n--- ${file.name} ---\n".toByteArray())
                RandomAccessFile(file, "r").use { input ->
                    val size = input.length()
                    val cap = 256 * 1024
                    if (size <= cap) {
                        val bytes = ByteArray(size.toInt())
                        input.readFully(bytes)
                        out.write(redactPaths(context, String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8))
                    } else {
                        val header = ByteArray(16 * 1024)
                        input.readFully(header)
                        val marker = "\n[KartPad: middle omitted; recent tail follows]\n"
                        val tail = ByteArray(cap - header.size - marker.length)
                        input.seek(size - tail.size)
                        input.readFully(tail)
                        val combined = String(header, Charsets.UTF_8) + marker + String(tail, Charsets.UTF_8)
                        out.write(redactPaths(context, combined).toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    fun write(context: Context, destination: Uri, sessionId: String? = null) {
        val root = logsRoot(context)
        val available = sessions(context)
        val session = if (sessionId == null) available.firstOrNull()
            else available.firstOrNull { it.id == sessionId }
                ?: error("The selected game session is no longer available. Choose it again.")
        val directory = session?.let { File(root, it.id).canonicalFile }
        // One game session only. Root-level health history may cover unrelated runs.
        val files = directory?.listFiles().orEmpty()
            .filter { it.isFile && (it.name == "console.log" || (it.name.startsWith("crash_") && it.extension == "txt")) }
            .filter { it.absoluteFile == it.canonicalFile }
            .sortedWith(compareByDescending<File> { it.name == "console.log" }.thenByDescending { it.lastModified() })
            .take(MAX_FILES)
        val output = context.contentResolver.openOutputStream(destination, "w")
            ?: error("The chosen destination could not be opened.")
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("README.txt"))
            zip.write(buildString {
                appendLine("Private KartPad diagnostics from a modified WiiCompiled build. Review before sharing.")
                appendLine("Export-time app version (not necessarily this session): ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("Export-time device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; API ${android.os.Build.VERSION.SDK_INT}")
                appendLine("report-context.json describes export time, not the source/version of older logs.")
                appendLine("The selected console.log header is retained. If it has no version, the session runtime version is unknown.")
                appendLine("Selected game session: ${session?.id ?: "none available"}")
                appendLine("Selected session profile: ${session?.profileLabel ?: "unavailable"}")
                appendLine("Draw self-check: ${drawSelfCheck(context, directory)}")
                appendLine("Session console last-written time (Unix ms): ${session?.modified ?: "unavailable"}")
                appendLine("Read Logs/${session?.id ?: "<no session>"}/console.log and any crash text from the same folder.")
                appendLine("Runtime logs are from this session. OS-exits separately contains up to three recent app ANR/native-crash traces and their timestamps, when Android retains them.")
                appendLine("Each log contains at most $MAX_FILE_BYTES bytes: its original header and recent tail, with an explicit gap marker if shortened.")
                appendLine("Files may contain private details. Share only reviewed relevant text, never this entire private ZIP or game data.")
                appendLine("Log files: ${files.size}")
            }.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("report-context.json"))
            zip.write(KartPadReportContext.snapshot(context, null).toString(2).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("process-exits.json"))
            zip.write(redactPaths(context, KartPadExitDiagnostics.snapshot(context)).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            KartPadExitTraces.write(context, zip)
            zip.putNextEntry(ZipEntry("health-history.txt"))
            zip.write(healthEvidence(context, root))
            zip.closeEntry()
            for (file in files) {
                zip.putNextEntry(ZipEntry("Logs/" + file.relativeTo(root).invariantSeparatorsPath))
                RandomAccessFile(file, "r").use { input ->
                    val readUpTo = { maxLen: Int ->
                        val out = java.io.ByteArrayOutputStream(maxLen)
                        val chunk = ByteArray(minOf(maxLen, 16 * 1024))
                        var remaining = maxLen
                        while (remaining > 0) {
                            val read = input.read(chunk, 0, minOf(chunk.size, remaining))
                            if (read <= 0) break
                            out.write(chunk, 0, read)
                            remaining -= read
                        }
                        out.toByteArray()
                    }
                    val size = input.length()
                    val text = if (size <= MAX_FILE_BYTES) {
                        String(readUpTo(size.toInt()), Charsets.UTF_8)
                    } else {
                        val header = readUpTo(16 * 1024)
                        val marker = "\n\n[KartPad export: middle of log omitted; recent tail follows]\n\n"
                        val tailSize = (MAX_FILE_BYTES - header.size - marker.length).toInt().coerceAtLeast(0)
                        val seekPos = (size - tailSize).coerceAtLeast(0L)
                        input.seek(seekPos)
                        val tail = readUpTo(tailSize)
                        String(header, Charsets.UTF_8) + marker + String(tail, Charsets.UTF_8)
                    }
                    zip.write(redactPaths(context, text).toByteArray(Charsets.UTF_8))
                }
                zip.closeEntry()
            }
        }
    }
}
