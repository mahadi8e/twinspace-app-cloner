package top.niunaijun.blackboxa.util

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * TwinSpace, 2026-11-28: "Export log" (Settings).
 *
 * Dumps this app's own TS_BOOT / TS_ACCT log lines plus the crash
 * buffer to a file in app-private storage
 * (getCacheDir()/twinspace-logs/) and shares it through a
 * FileProvider, so the log can be sent without a PC. It used to be
 * debug-only; it is now shown in release builds too because Md has
 * no PC and this is the only way to get a guest-crash log off the
 * phone.
 *
 * Privacy: the file lives in app-private cache only — never public
 * Downloads, never external storage — and it is shared only through
 * the share sheet the user chooses. Nothing is uploaded anywhere.
 *
 * An app can read its OWN logs via `logcat -d` without READ_LOGS
 * (that permission is only needed for other UIDs' logs), and the
 * host, :black server and guest processes all run under the host UID,
 * so their TS_BOOT / TS_ACCT lines are all readable here.
 */
object LogExporter {

    private const val TAG = "LogExporter"

    /**
     * TwinSpace, 2026-11-28: caps for the exported file. The log
     * buffer holds hours of lines and the exported file grows with
     * every export -- Md uploads it over chat, so it must stay
     * small. Only the most recent lines are kept; they are the ones
     * that matter for diagnosis.
     */
    private const val MAX_LOG_LINES = 800
    private const val MAX_CRASH_LINES = 150

    /**
     * TwinSpace, 2026-11-29: wall-clock time when this process
     * started. Only log lines newer than this are exported, so old
     * crashes from previous sessions do not reappear (the crash
     * buffer is not reliably cleared by `logcat -c`).
     */
    private val appStartWallMs: Long = run {
        try {
            System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
        } catch (e: Exception) {
            0L
        }
    }

    // "11-29 20:30:07.970" at the start of a `logcat -v time` line.
    private val logTimeRegex = Regex("""^(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})""")
    // "(21676):" — the pid in a `logcat -v time` line.
    private val logPidRegex = Regex("""\((\d+)\):""")
    // "handleBindApplication done pkg=... process=..." — maps a pid
    // to its virtual process name, even after it exited.
    private val bindDoneRegex = Regex("""\((\d+)\):.*handleBindApplication done pkg=\S+ process=(\S+)""")

    /**
     * True when [line] is newer than the app's start (or has no
     * parseable timestamp, in which case it is kept — better to
     * include a line than to lose it, e.g. the "beginning of"
     * section headers).
     */
    private fun isNewerThanAppStart(line: String): Boolean {
        if (appStartWallMs <= 0L) return true
        val m = logTimeRegex.find(line) ?: return true
        val (month, day, hour, min, sec, ms) = m.destructured
        val cal = Calendar.getInstance().apply {
            set(Calendar.MONTH, month.toInt() - 1)
            set(Calendar.DAY_OF_MONTH, day.toInt())
            set(Calendar.HOUR_OF_DAY, hour.toInt())
            set(Calendar.MINUTE, min.toInt())
            set(Calendar.SECOND, sec.toInt())
            set(Calendar.MILLISECOND, ms.toInt())
        }
        var t = cal.timeInMillis
        // Year boundary: a Dec 31 line read on Jan 1 parses a year
        // ahead; pull it back.
        if (t > System.currentTimeMillis() + 2 * 60 * 60 * 1000L) {
            cal.add(Calendar.YEAR, -1)
            t = cal.timeInMillis
        }
        return t >= appStartWallMs - 2000L
    }

    /**
     * Builds pid -> virtual process name from the currently running
     * processes (ActivityManager) and from handleBindApplication
     * "done" lines in [lines] (which also covers processes that
     * already exited, e.g. a crashed :background).
     */
    private fun buildPidMap(context: Context, lines: List<String>): Map<Int, String> {
        val map = HashMap<Int, String>()
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.forEach { info ->
                map[info.pid] = info.processName
            }
        } catch (e: Exception) {
            Log.e(TAG, "getRunningAppProcesses failed: ${e.message}")
        }
        for (line in lines) {
            val m = bindDoneRegex.find(line) ?: continue
            val (pid, proc) = m.destructured
            try {
                map[pid.toInt()] = proc
            } catch (e: Exception) {
                // ignore a malformed pid
            }
        }
        return map
    }

    /** Appends " [processName]" to [line] when its pid is known. */
    private fun annotateLine(line: String, pidMap: Map<Int, String>): String {
        val m = logPidRegex.find(line) ?: return line
        val name = try {
            pidMap[m.groupValues[1].toInt()]
        } catch (e: Exception) {
            null
        } ?: return line
        return "$line [$name]"
    }

    /**
     * Writes the log lines to
     * getCacheDir()/twinspace-logs/twinspace-log-<timestamp>.txt and
     * returns the file, or null on failure. When logcat returns no
     * matching lines (e.g. the buffer was cleared), the file is still
     * written with a note saying so, plus the time.
     *
     * TwinSpace, 2026-11-29: no tag filter any more — level W and
     * above for ALL tags (main + crash buffers), TS_BOOT/TS_ACCT at
     * D, only lines newer than the app's start, and each line is
     * marked with its virtual process name when known.
     *
     * Must be called off the main thread: `logcat` and file I/O block.
     */
    fun export(context: Context): File? {
        return try {
            val lines = readLogLines()
            val crashLines = readCrashLines()
            // Mark each line with its virtual process name when known.
            val pidMap = buildPidMap(context, lines + crashLines)
            val annotatedLines = lines.map { annotateLine(it, pidMap) }
            val annotatedCrashLines = crashLines.map { annotateLine(it, pidMap) }
            val dir = File(context.cacheDir, "twinspace-logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "twinspace-log-$stamp.txt")
            val header = StringBuilder()
                .append("TwinSpace log export — ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                .append("\nTags: *:W, TS_BOOT:D, TS_ACCT:D (all tags W+, TS_BOOT/TS_ACCT at D); only lines newer than app start; [process] appended when known\n")
            if (lines.isEmpty()) {
                header.append("No log lines were captured — ")
                    .append("the log buffer may have been cleared, or the app ")
                    .append("has not logged anything since boot.\n")
            }
            header.append("\n")
            val body = StringBuilder(header)
                .append(annotatedLines.joinToString("\n"))
            // The crash buffer is where the actual crash lives: a Java
            // crash shows as FATAL EXCEPTION (AndroidRuntime) and a
            // native crash as "Fatal signal" (DEBUG). Neither is ever
            // in the TS_BOOT / TS_ACCT lines above, so without this
            // section a guest that dies before handleBindApplication
            // leaves no clue why it died.
            body.append("\n\n--------- beginning of crash\n")
            if (annotatedCrashLines.isEmpty()) {
                body.append("No crash-buffer lines were captured.\n")
            } else {
                body.append(annotatedCrashLines.joinToString("\n"))
            }
            body.append("\n")
            file.writeText(body.toString())
            file
        } catch (e: Exception) {
            Log.e(TAG, "Export log failed: ${e.message}")
            null
        }
    }

    /**
     * TwinSpace, 2026-11-28: "Clear log" (Settings). Deletes the old
     * logs so the next export stays small and easy to upload.
     *
     * The exported file grows because the crash buffer keeps every
     * old crash (hours of FATAL EXCEPTIONs pile up), and Md uploads
     * the file over chat. Clearing wipes the device's log buffers
     * (`logcat -c`, main + crash) and deletes the previously
     * exported .txt files in getCacheDir()/twinspace-logs/, so the
     * next export only has fresh lines.
     *
     * `logcat -c` is best-effort: clearing the buffer can fail
     * without READ_LOGS (an app may only read its own logs). The old
     * exported files are always deleted, and the export itself caps
     * its sections (see below), so the file stays small even when
     * the buffer clear is refused.
     *
     * Must be called off the main thread: `logcat` and file I/O block.
     * Returns true when the log buffer was cleared.
     */
    fun clear(context: Context): Boolean {
        var cleared = false
        try {
            // -c clears the buffer; -b crash clears the crash buffer.
            val main = Runtime.getRuntime().exec(arrayOf("logcat", "-c"))
            main.waitFor()
            val crash = Runtime.getRuntime().exec(arrayOf("logcat", "-b", "crash", "-c"))
            crash.waitFor()
            cleared = main.exitValue() == 0 && crash.exitValue() == 0
        } catch (e: Exception) {
            Log.e(TAG, "logcat -c failed: ${e.message}")
        }
        // Always delete the previously exported files, even when the
        // buffer clear was refused -- they are the files Md uploads.
        try {
            val dir = File(context.cacheDir, "twinspace-logs")
            dir.listFiles()?.forEach { file ->
                try { file.delete() } catch (e: Exception) { /* keep going */ }
            }
        } catch (e: Exception) {
            Log.e(TAG, "deleting old log files failed: ${e.message}")
        }
        return cleared
    }

    /**
     * Shares [file] with an ACTION_SEND intent through the app's
     * FileProvider (${applicationId}.fileprovider). Returns false if
     * the share could not be started.
     *
     * NOTE: callers pass the APPLICATION context (SettingFragment
     * uses applicationContext), so the chooser intent MUST carry
     * FLAG_ACTIVITY_NEW_TASK — without it, startActivity() from a
     * non-Activity context throws AndroidRuntimeException and the
     * share silently fails with "Could not export the log".
     * (Fixed 2026-11-28 ~19:35 +06: the first release build with
     * Export log failed exactly this way.)
     */
    fun share(context: Context, file: File): Boolean {
        return try {
            val uri: Uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(intent, "Share TwinSpace log").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Share log failed: ${e.message}")
            false
        }
    }

    /**
     * Reads the main log buffer.
     *
     * TwinSpace, 2026-11-29: no tag filter any more — `*:W` for ALL
     * tags, plus TS_BOOT and TS_ACCT at D. All guest processes share
     * the host UID, so the app's own logcat contains GMS/Play Store
     * output, and that is what we need now that the failure is
     * inside GMS. Only lines newer than the app's start are kept
     * (see isNewerThanAppStart). The file stays app-private
     * (getCacheDir) and this is a debug-only export — nothing is
     * uploaded anywhere.
     *
     * TwinSpace, 2026-11-28: capped to the most recent 800 lines.
     * The buffer holds hours of lines, and the exported file grows
     * with every export -- Md uploads it over chat, so a huge file
     * is a problem. The most recent lines are the ones that matter
     * for diagnosis (the sign-in attempts are minutes old), so older
     * lines are dropped.
     */
    private fun readLogLines(): List<String> {
        val out = ArrayList<String>()
        try {
            // -b main so the crash buffer isn't dumped here too.
            // -d dumps and exits.
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-b", "main", "-v", "time", "*:W", "TS_BOOT:D", "TS_ACCT:D")
            )
            proc.inputStream.bufferedReader().useLines { seq ->
                seq.forEach { line ->
                    if (line.isNotBlank() && isNewerThanAppStart(line)) out.add(line)
                }
            }
            proc.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "logcat failed: ${e.message}")
        }
        return if (out.size > MAX_LOG_LINES) out.subList(out.size - MAX_LOG_LINES, out.size) else out
    }

    /**
     * Reads the crash buffer (-b crash), which holds the actual crash
     * for this UID: FATAL EXCEPTION (Java) and "Fatal signal"
     * (native). An app can read its own crashes here without
     * READ_LOGS, and the guest processes run under the host UID, so
     * their crashes are included. Returns an empty list on failure.
     *
     * TwinSpace, 2026-11-29: only lines newer than the app's start
     * are kept, so old crashes from previous sessions do not
     * reappear.
     *
     * TwinSpace, 2026-11-28: capped to the most recent 150 lines.
     * The crash buffer is the part that grows fastest -- every old
     * crash (hours back) is kept, and the same crash repeats dozens
     * of times. Only the most recent crashes matter, and capping
     * keeps the exported file small enough to upload.
     */
    private fun readCrashLines(): List<String> {
        val out = ArrayList<String>()
        try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-b", "crash", "-v", "time")
            )
            proc.inputStream.bufferedReader().useLines { seq ->
                seq.forEach { line ->
                    if (line.isNotBlank() && isNewerThanAppStart(line)) out.add(line)
                }
            }
            proc.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "logcat -b crash failed: ${e.message}")
        }
        return if (out.size > MAX_CRASH_LINES) out.subList(out.size - MAX_CRASH_LINES, out.size) else out
    }
}
