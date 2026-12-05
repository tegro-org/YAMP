package org.tegro.yamp.diag

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One item of the collection: a fixed shell command and the zip entry its output goes to. */
data class DiagItem(
    val file: String,
    val command: String,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val capBytes: Int = DEFAULT_CAP_BYTES,
    /** Long logs: read to the end and keep the newest lines within the cap (see [LogTail]). */
    val keepNewest: Boolean = false,
    /** Lines containing any of these are left out (counted in the header). */
    val dropContaining: List<String> = emptyList(),
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
        const val DEFAULT_CAP_BYTES = 8 * 1024 * 1024
    }
}

/**
 * The fixed command set (docs/diag-tool.md). Nothing here is built from user input: the only variable part is the
 * logcat start time, which Diag formats itself.
 */
object DiagCommands {
    const val YAMP_PACKAGE = "org.tegro.music.yamp"
    const val PID_FILE = "yamp_pid.txt"
    const val PROCESSES_FILE = "processes.txt"
    const val AUDIO_FLINGER_FILE = "audio_flinger.txt"

    /** For each removable-mount candidate: `id` once, then mode/owner, `stat` and the first entries of its listing. */
    private const val CANDIDATE_LOOP = "id; for d in /storage/* /mnt/media_rw/*; do echo \"=== \$d\"; ls -ld \"\$d\" 2>&1; " +
        "stat \"\$d\" 2>&1; ls -la \"\$d/\" 2>&1 | head -n 20; done"

    /** How far back the system log goes: a ride's worth. */
    const val LOGCAT_WINDOW_MS = 2L * 60 * 60 * 1000
    private const val LOGCAT_TIMEOUT_MS = 30_000L

    /** The head unit's log noise: ~51k lines a ride that pushed everything useful out of the cap. */
    val LOGCAT_SPAM = listOf("CarPlayService not found")

    /** System crash/ANR record kinds kept by DropBoxManager. */
    val DROPBOX_TAGS = listOf("data_app_anr", "data_app_crash", "data_app_native_crash", "SYSTEM_TOMBSTONE", "system_app_anr")
    private const val DROPBOX_CAP_BYTES = 1024 * 1024

    fun items(now: Date): List<DiagItem> = listOf(
        DiagItem(AUDIO_FLINGER_FILE, "dumpsys media.audio_flinger"),
        DiagItem("audio.txt", "dumpsys audio"),
        DiagItem("media_session.txt", "dumpsys media_session"),
        // The BT stack's own view: A2DP sink state, which device is active, profile priorities and handovers —
        // the facts behind the head unit's auto-pause on phone audio (docs/bt-autoresume.md in the Personal repo).
        DiagItem("bluetooth_manager.txt", "dumpsys bluetooth_manager"),
        DiagItem("getprop.txt", "getprop"),
        DiagItem(
            "logcat.txt",
            // All four buffers: the 2026-11-16 snapshots had only system + crash (the default on the unit)
            "logcat -d -v threadtime -b main -b system -b events -b crash -T '${logcatSince(now)}'",
            timeoutMs = LOGCAT_TIMEOUT_MS,
            keepNewest = true,
            dropContaining = LOGCAT_SPAM,
        ),
        // The crash and events buffers last until reboot, so a crash and the am_anr/am_kill/am_proc_died lines stay
        // available after the drop-box text is purged and outside logcat.txt's 2 h window.
        DiagItem("logcat_crash.txt", "logcat -b crash -d -v threadtime", timeoutMs = LOGCAT_TIMEOUT_MS, capBytes = DROPBOX_CAP_BYTES, keepNewest = true),
        DiagItem("logcat_events.txt", "logcat -b events -d -v threadtime", timeoutMs = LOGCAT_TIMEOUT_MS, capBytes = DROPBOX_CAP_BYTES, keepNewest = true),
        DiagItem("yamp_package.txt", "dumpsys package $YAMP_PACKAGE"),
        // Who is who in the audio_flinger dump: YAMP's pid, and the apps attaching effects to its session
        DiagItem(PID_FILE, "pidof $YAMP_PACKAGE"),
        DiagItem(PROCESSES_FILE, "ps -A -o PID,NAME"),
        // Removable storage (the 2026-11-24 USB stick): YAMP probes /storage/<uuid> and /mnt/media_rw/<uuid>; on the
        // head unit the first does not exist and the second is EACCES. /proc/mounts is the kernel's own view, `sm` is
        // what vold knows — together they show where the stick really is.
        DiagItem("storage_mounts.txt", "cat /proc/mounts"),
        DiagItem("storage_volumes.txt", "sm list-volumes all"),
        DiagItem("storage_listing.txt", "ls -la /storage /mnt /mnt/media_rw"),
        // The same folders as YAMP's uid sees them: the shell may read what the app cannot, and the other way round
        DiagItem("storage_app_storage.txt", "run-as $YAMP_PACKAGE ls -la /storage"),
        DiagItem("storage_app_mnt.txt", "run-as $YAMP_PACKAGE ls -la /mnt"),
        DiagItem("storage_app_media_rw.txt", "run-as $YAMP_PACKAGE ls -la /mnt/media_rw"),
        // Every /storage/* and /mnt/media_rw/* entry one by one (the 2026-11-24 mount is /storage/udisk1, not the UUID):
        // owner and mode, stat, and whether the listing works. run-as keeps the app's uid but may not carry its
        // storage groups (sdcard_r from READ_EXTERNAL_STORAGE), so an EACCES here is not final: YAMP's own journal
        // (`LOCAL MOUNT …` in yamp/yamp.log) records the same candidates as the app process really sees them.
        DiagItem("storage_candidates.txt", "sh -c '$CANDIDATE_LOOP'"),
        DiagItem("storage_app_candidates.txt", "run-as $YAMP_PACKAGE sh -c '$CANDIDATE_LOOP'"),
    ) + DROPBOX_TAGS.map { tag ->
        // The system's own crash records: an ANR kill or a native crash leaves no trace in YAMP's crash log
        // (the 2026-11-16 Back-button death). Entries print oldest first, so a capped file keeps the newest.
        DiagItem("dropbox/$tag.txt", "dumpsys dropbox --print $tag", capBytes = DROPBOX_CAP_BYTES, keepNewest = true)
    } + listOf(
        // run-as works only for a debuggable YAMP; it starts in YAMP's data directory. Only these two folders are read.
        DiagItem("yamp/yamp.log", "run-as $YAMP_PACKAGE cat files/logs/yamp.log"),
        DiagItem("yamp/yamp.1.log", "run-as $YAMP_PACKAGE cat files/logs/yamp.1.log"),
        DiagItem(
            "yamp/crashes.txt",
            "run-as $YAMP_PACKAGE sh -c 'for f in files/crashes/crash_*.txt; do " +
                "[ -f \"\$f\" ] || continue; echo \"=== \$f\"; cat \"\$f\"; done'",
        ),
    )

    /** logcat's `-T` time format, on the device's clock. */
    fun logcatSince(now: Date): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(now.time - LOGCAT_WINDOW_MS))
}
