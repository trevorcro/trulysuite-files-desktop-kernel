package org.unifiedhub.truly_files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Smaller screenshots (the user asked, 2026-11-09: "save all screenshots as
 * more compressed images"; mockups A to D approved): each screenshot (a PNG
 * or JPEG in a Screenshots folder) saved again as WebP, in the same folder
 * with the same name and date. Only screenshots: never a photo or a video.
 *
 *  - How small ([level]): exact (lossless WebP, not one dot changes), sharp
 *    (WebP 90: text stays crisp) or smallest (WebP 70). A copy that would
 *    not come out at least 10% smaller is not made: the original stays.
 *  - The original waits a week in this app's own Trash
 *    (Pictures/.TrulyScreenshotTrash, hidden from galleries, a list of where
 *    each came from) unless "Keep the originals" is off; it can be put back
 *    until the week is up ([emptyDue] at each start and each run).
 *  - The ones already on the phone: [ShrinkService], a foreground service
 *    that carries on with the app closed, waits while the battery is under
 *    15% (not charging), and says when it is done.
 *  - New ones: [NewScreenshotJob], woken by Android when a picture is
 *    added (JobScheduler content trigger, no app running), shrinks each
 *    screenshot a few minutes after it is taken.
 *
 * Needs All files access (MANAGE_EXTERNAL_STORAGE, truly_files' alone) to
 * write in the Screenshots folder.
 */
object ScreenshotShrinker {
    const val PREFS = "screenshot_shrink"
    private const val TRASH = ".TrulyScreenshotTrash"
    private const val TRASH_LIST = "trash.json"
    const val KEEP_DAYS = 7L
    private const val MIN_SAVING = 0.10
    private const val NEW_AFTER_MS = 3 * 60_000L

    fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun level(context: Context): String = prefs(context).getString("level", "sharp") ?: "sharp"
    fun keepOriginals(context: Context): Boolean = prefs(context).getBoolean("keep", true)
    fun newOn(context: Context): Boolean = prefs(context).getBoolean("new", false)

    /** A screenshot on the phone: its file and size. */
    data class Shot(val file: File, val bytes: Long, val id: Long)

    /** Every PNG or JPEG screenshot, newest first. */
    fun screenshots(context: Context, since: Long = 0): List<Shot> {
        val shots = mutableListOf<Shot>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.SIZE,
        )
        val where = StringBuilder(
            "(${MediaStore.Images.Media.MIME_TYPE} = 'image/png' OR ${MediaStore.Images.Media.MIME_TYPE} = 'image/jpeg')" +
                " AND ${MediaStore.Images.Media.DATA} LIKE '%/Screenshots/%'",
        )
        if (since > 0) where.append(" AND ${MediaStore.Images.Media.DATE_ADDED} >= ${since / 1000}")
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, where.toString(), null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1) ?: continue
                    val file = File(path)
                    if (file.exists() && !path.contains("/$TRASH/")) shots += Shot(file, c.getLong(2), c.getLong(0))
                }
            }
        } catch (e: Exception) {
            // No access yet: nothing to list.
        }
        return shots
    }

    private fun format(level: String): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= 30) {
            if (level == "exact") Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

    private fun quality(level: String): Int = when (level) {
        "exact" -> 100
        "smallest" -> 70
        else -> 90
    }

    /** [shot] as WebP at [level], as bytes; null when it can't be read. */
    fun encode(file: File, level: String): ByteArray? {
        val bitmap = try {
            BitmapFactory.decodeFile(file.path)
        } catch (e: Throwable) {
            null
        } ?: return null
        return try {
            val out = java.io.ByteArrayOutputStream()
            bitmap.compress(format(level), quality(level), out)
            out.toByteArray()
        } catch (e: Throwable) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    /** How one went: made (before, after), skipped (would not be smaller), or failed. */
    data class Outcome(val made: Boolean, val skipped: Boolean, val before: Long, val after: Long)

    /** Shrinks one screenshot in place (same folder, name, date). */
    fun shrink(context: Context, shot: Shot, level: String, keep: Boolean): Outcome {
        val original = shot.file
        val before = original.length()
        val bytes = encode(original, level) ?: return Outcome(false, false, before, before)
        if (bytes.size > before * (1 - MIN_SAVING)) return Outcome(false, true, before, before)
        val target = File(original.parentFile, original.nameWithoutExtension + ".webp")
            .let { if (it.exists()) File(original.parentFile, original.nameWithoutExtension + "_s.webp") else it }
        val taken = original.lastModified()
        try {
            target.writeBytes(bytes)
            target.setLastModified(taken)
            // Checked: it opens, at the original's size.
            val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(target.path, check)
            val first = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(original.path, first)
            if (check.outWidth != first.outWidth || check.outHeight != first.outHeight) {
                target.delete()
                return Outcome(false, false, before, before)
            }
        } catch (e: Exception) {
            target.delete()
            return Outcome(false, false, before, before)
        }
        if (keep) toTrash(context, original, taken) else original.delete()
        forget(context, shot.id)
        MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf("image/webp"), null)
        setTaken(context, target, taken)
        return Outcome(true, false, before, target.length())
    }

    private fun forget(context: Context, id: Long) {
        try {
            context.contentResolver.delete(
                Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString()), null, null,
            )
        } catch (e: Exception) {}
    }

    /** The new copy sorts where the original did in galleries. */
    private fun setTaken(context: Context, file: File, taken: Long) {
        Thread {
            Thread.sleep(1500)
            try {
                val values = ContentValues().apply { put(MediaStore.Images.Media.DATE_TAKEN, taken) }
                context.contentResolver.update(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
                    "${MediaStore.Images.Media.DATA} = ?", arrayOf(file.path),
                )
            } catch (e: Exception) {}
        }.start()
    }

    // ------------------------------------------------------------------ Trash

    private fun trashDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), TRASH).apply {
            mkdirs()
            File(this, ".nomedia").let { if (!it.exists()) it.createNewFile() }
        }

    private fun trashList(): JSONArray {
        val file = File(trashDir(), TRASH_LIST)
        return try {
            if (file.exists()) JSONArray(file.readText()) else JSONArray()
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun saveTrash(list: JSONArray) {
        File(trashDir(), TRASH_LIST).writeText(list.toString())
    }

    @Synchronized
    private fun toTrash(context: Context, original: File, taken: Long) {
        val dir = trashDir()
        val kept = File(dir, "${System.currentTimeMillis()}_${original.name}")
        if (!original.renameTo(kept)) {
            original.copyTo(kept, overwrite = true)
            original.delete()
        }
        val list = trashList()
        list.put(
            JSONObject()
                .put("kept", kept.path)
                .put("from", original.path)
                .put("taken", taken)
                .put("at", System.currentTimeMillis())
                .put("bytes", kept.length()),
        )
        saveTrash(list)
    }

    /** {count, bytes, until (ms: when the newest goes)}. */
    @Synchronized
    fun trashState(): Map<String, Any> {
        val list = trashList()
        var bytes = 0L
        var newest = 0L
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            bytes += o.optLong("bytes")
            newest = maxOf(newest, o.optLong("at"))
        }
        return mapOf(
            "count" to list.length(),
            "bytes" to bytes,
            "until" to if (newest == 0L) 0L else newest + KEEP_DAYS * 86_400_000L,
        )
    }

    /** Deletes the originals whose week is up; [all]: every one now. */
    @Synchronized
    fun emptyDue(all: Boolean = false): Int {
        val list = trashList()
        val left = JSONArray()
        val due = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        var gone = 0
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            if (all || o.optLong("at") <= due) {
                File(o.optString("kept")).delete()
                gone++
            } else {
                left.put(o)
            }
        }
        saveTrash(left)
        return gone
    }

    /** Every original back where it was, its smaller copy deleted. */
    @Synchronized
    fun restoreAll(context: Context): Int {
        val list = trashList()
        var back = 0
        val left = JSONArray()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val kept = File(o.optString("kept"))
            val from = File(o.optString("from"))
            if (!kept.exists()) continue
            File(from.parentFile, from.nameWithoutExtension + ".webp").delete()
            File(from.parentFile, from.nameWithoutExtension + "_s.webp").delete()
            if (kept.renameTo(from) || runCatching { kept.copyTo(from, true); kept.delete() }.isSuccess) {
                from.setLastModified(o.optLong("taken"))
                MediaScannerConnection.scanFile(context, arrayOf(from.path), null, null)
                back++
            } else {
                left.put(o)
            }
        }
        saveTrash(left)
        return back
    }

    // ----------------------------------------------------------- new ones

    private const val JOB_NEW = 7431
    private const val JOB_LATER = 7432

    /** Android wakes [NewScreenshotJob] when a picture is added, while "new" is on. */
    fun watchNew(context: Context) {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        if (!newOn(context)) {
            jobs.cancel(JOB_NEW)
            jobs.cancel(JOB_LATER)
            return
        }
        val job = JobInfo.Builder(JOB_NEW, ComponentName(context, NewScreenshotJob::class.java))
            .addTriggerContentUri(
                JobInfo.TriggerContentUri(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS,
                ),
            )
            .setTriggerContentUpdateDelay(NEW_AFTER_MS)
            .setTriggerContentMaxDelay(NEW_AFTER_MS * 3)
            .build()
        try {
            jobs.schedule(job)
        } catch (e: Exception) {}
    }

    /** The new screenshots taken since the last look, at least a few minutes old. */
    fun shrinkNew(context: Context) {
        val prefs = prefs(context)
        val since = prefs.getLong("newSince", System.currentTimeMillis() - 86_400_000L)
        val cutoff = System.currentTimeMillis() - NEW_AFTER_MS
        val level = level(context)
        val keep = keepOriginals(context)
        var newest = since
        for (shot in screenshots(context, since)) {
            if (shot.file.lastModified() > cutoff) continue
            shrink(context, shot, level, keep)
            newest = maxOf(newest, shot.file.lastModified())
        }
        prefs.edit().putLong("newSince", maxOf(newest, since)).apply()
        emptyDue()
    }

    // ------------------------------------------------------- the big run

    /** Where the run of the ones already on the phone is, for the page. */
    @Volatile var progress: Map<String, Any?> = mapOf("running" to false)

    /**
     * Running from here on, not from the first screenshot: listing them
     * takes over a second on a full phone, and the page, told "not running"
     * meanwhile, stopped asking and stayed at "Starting..." (2026-12-20).
     */
    fun startAll(context: Context) {
        if (progress["running"] != true) {
            progress = mapOf("running" to true, "done" to 0, "of" to 0)
        }
        val intent = Intent(context, ShrinkService::class.java)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
    }

    fun stopAll() {
        ShrinkService.stopping = true
    }

    fun batteryLow(context: Context): Boolean {
        val status = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return false
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return !plugged && level >= 0 && scale > 0 && level * 100 / scale < 15
    }
}

/** Android's content trigger: a picture was added. */
class NewScreenshotJob : JobService() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onStartJob(params: JobParameters?): Boolean {
        worker.execute {
            try {
                ScreenshotShrinker.shrinkNew(this)
            } finally {
                // A content-trigger job runs once: watched again.
                ScreenshotShrinker.watchNew(this)
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

/**
 * The ones already on the phone, made smaller with the app open or closed:
 * a foreground service (mediaProcessing on Android 15+, dataSync before)
 * with its progress in the notification,
 * and "done" when it ends.
 */
class ShrinkService : Service() {
    companion object {
        @Volatile var stopping = false

        /** A run is going: a second start is ignored. */
        @Volatile private var busy = false
        private const val CHANNEL = "smaller_screenshots"
        private const val ID = 7433
        private const val DONE_ID = 7434
    }

    private val worker = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Android 15+ gives a mediaProcessing (or dataSync) service 6 hours in
     * any 24 and then calls this; it must stop within seconds or Android
     * ends the app as broken. The run stops after the screenshot it is on,
     * says "Stopped", and the rest wait for the next run (one made smaller
     * is WebP, so it is not done again). 2026-11-12.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopping = true
        // At once, not after the screenshot or the low-battery wait (up to
        // a minute): only a few seconds are allowed.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun channel(): String {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager?.getNotificationChannel(CHANNEL) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Smaller screenshots", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
        return CHANNEL
    }

    private fun open(): PendingIntent? =
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

    private fun note(text: String, done: Int, of: Int) = NotificationCompat.Builder(this, channel())
        .setSmallIcon(android.R.drawable.ic_menu_gallery)
        .setContentTitle("Making screenshots smaller")
        .setContentText(text)
        .setProgress(of, done, of == 0)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(open())
        .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (busy) return START_NOT_STICKY
        // mediaProcessing where it exists (Android 15+): pictures converted,
        // which is what this is (2026-11-12, for Google Play's review);
        // dataSync before it.
        val type = when {
            Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        try {
            // Android's own call, not ServiceCompat's: that one drops every
            // type it does not know, mediaProcessing among them (androidx
            // core 1.13 to 1.18), which left no type at all, and Android
            // refused the service (found 2026-12-20).
            val starting = note("Starting", 0, 0)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, starting, type) else startForeground(ID, starting)
        } catch (e: Exception) {
            Log.e("ShrinkService", "not started", e)
            ScreenshotShrinker.progress = mapOf("running" to false, "refused" to true)
            stopSelf()
            return START_NOT_STICKY
        }
        busy = true
        stopping = false
        worker.execute { run() }
        return START_NOT_STICKY
    }

    private fun run() {
        val shots = ScreenshotShrinker.screenshots(this)
        val level = ScreenshotShrinker.level(this)
        val keep = ScreenshotShrinker.keepOriginals(this)
        val manager = getSystemService(NotificationManager::class.java)
        val started = System.currentTimeMillis()
        var done = 0
        var made = 0
        var skipped = 0
        var failed = 0
        var were = 0L
        var now = 0L
        fun publish(waiting: Boolean, running: Boolean) {
            ScreenshotShrinker.progress = mapOf(
                "running" to running, "waiting" to waiting, "done" to done, "of" to shots.size,
                "made" to made, "skipped" to skipped, "failed" to failed,
                "were" to were, "now" to now, "started" to started, "stopped" to stopping,
            )
        }
        publish(false, true)
        for (shot in shots) {
            if (stopping) break
            while (ScreenshotShrinker.batteryLow(this) && !stopping) {
                publish(true, true)
                manager?.notify(ID, note("Waiting: the battery is under 15%", done, shots.size))
                Thread.sleep(60_000)
            }
            if (stopping) break
            val outcome = try {
                ScreenshotShrinker.shrink(this, shot, level, keep)
            } catch (e: Throwable) {
                ScreenshotShrinker.Outcome(false, false, shot.bytes, shot.bytes)
            }
            done++
            when {
                outcome.made -> {
                    made++
                    were += outcome.before
                    now += outcome.after
                }
                outcome.skipped -> skipped++
                else -> failed++
            }
            publish(false, true)
            if (done % 5 == 0) manager?.notify(ID, note("$done of ${shots.size}", done, shots.size))
        }
        publish(false, false)
        busy = false
        ScreenshotShrinker.prefs(this).edit()
            .putString("last", JSONObject(ScreenshotShrinker.progress).toString()).apply()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        val saved = (were - now).coerceAtLeast(0)
        manager?.notify(
            DONE_ID,
            NotificationCompat.Builder(this, channel())
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle(if (stopping) "Stopped making screenshots smaller" else "Screenshots made smaller")
                .setContentText("$made made smaller, ${saved / 1_048_576} MB less")
                .setContentIntent(open())
                .setAutoCancel(true)
                .build(),
        )
        stopSelf()
    }
}
