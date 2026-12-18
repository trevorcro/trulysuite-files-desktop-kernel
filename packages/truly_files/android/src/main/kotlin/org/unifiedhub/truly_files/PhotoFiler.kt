package org.unifiedhub.truly_files

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.Calendar

/**
 * Truly Suite Photo Filer's Photo Filer (the user asked, 2026-10-11;
 * lib/services/photo_filer.dart): every day at the time its settings say,
 * a notification asks to file the day's photos, videos and screenshots.
 * Tapping it opens the app, which shows the filer.
 *
 * `trustedmutuals/storage`: `schedule` {on, hour, minute} sets (or, off,
 * cancels) the daily notification; `notificationsAllowed`;
 * `askNotifications` (Android 13+'s POST_NOTIFICATIONS).
 *
 * An inexact alarm, once a day (no exact-alarm permission: a few minutes
 * late is fine), set again for the next day each time it goes off and after
 * the phone restarts ([PhotoFilerReceiver], in truly_files' manifest).
 *
 * truly_files' (the user asked, 2026-10-21), from All In One's: the same
 * channel and calls; any app's activity, and its notification opens that
 * app's own launch screen.
 */
object PhotoFiler {
    const val CHANNEL = "trustedmutuals/storage"
    private const val NOTIFY_CHANNEL = "photo_filer"
    private const val PREFS = "photo_filer"
    private const val CODE = 7411

    fun register(
        activity: Activity,
        messenger: BinaryMessenger,
        withPermissions: (Array<String>, () -> Unit) -> Unit,
    ) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "schedule" -> {
                    val on = call.argument<Boolean>("on") == true
                    val hour = call.argument<Int>("hour") ?: 20
                    val minute = call.argument<Int>("minute") ?: 0
                    prefs(activity).edit()
                        .putBoolean("on", on).putInt("hour", hour).putInt("minute", minute)
                        .apply()
                    schedule(activity)
                    result.success(null)
                }
                // Files (the Photo Filer's second tab, 2026-10-18): every
                // folder needs All files access on Android 11 and later.
                "allFiles" -> result.success(
                    Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager(),
                )
                "askAllFiles" -> {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val intent = try {
                            android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                android.net.Uri.parse("package:${activity.packageName}"),
                            )
                        } catch (e: Exception) {
                            android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        }
                        try {
                            activity.startActivity(intent)
                        } catch (e: Exception) {
                            activity.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                            )
                        }
                    } else {
                        withPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE)) {}
                    }
                    result.success(null)
                }
                // The phone's own storage, then each SD card or USB drive.
                "roots" -> {
                    val sm = activity.getSystemService(android.os.storage.StorageManager::class.java)
                    val roots = mutableListOf<Map<String, Any?>>()
                    if (Build.VERSION.SDK_INT >= 30 && sm != null) {
                        for (v in sm.storageVolumes) {
                            val dir = v.directory ?: continue
                            roots.add(mapOf(
                                "path" to dir.absolutePath,
                                "name" to (if (v.isPrimary) "Phone storage" else v.getDescription(activity)),
                                "removable" to v.isRemovable,
                            ))
                        }
                    }
                    if (roots.isEmpty()) {
                        roots.add(mapOf(
                            "path" to android.os.Environment.getExternalStorageDirectory().absolutePath,
                            "name" to "Phone storage",
                            "removable" to false,
                        ))
                    }
                    result.success(roots)
                }
                "notificationsAllowed" -> result.success(notificationsAllowed(activity))
                "askNotifications" -> if (Build.VERSION.SDK_INT >= 33) {
                    withPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) {
                        result.success(notificationsAllowed(activity))
                    }
                } else {
                    result.success(notificationsAllowed(activity))
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun notificationsAllowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun pending(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            CODE,
            Intent(context, PhotoFilerReceiver::class.java).setAction(PhotoFilerReceiver.ACTION_ASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** The next one, from what the settings last said; none when off. */
    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pending(context)
        alarms.cancel(pi)
        val p = prefs(context)
        if (!p.getBoolean("on", false)) return
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, p.getInt("hour", 20))
            set(Calendar.MINUTE, p.getInt("minute", 0))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 1000) add(Calendar.DAY_OF_YEAR, 1)
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pi)
    }

    fun ask(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(NOTIFY_CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(NOTIFY_CHANNEL, "Photo Filer", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "Each day, a reminder to file the day's photos and videos"
                    },
                )
            }
        }
        // The app this is in: its own launch screen.
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setPackage(context.packageName)
        val open = PendingIntent.getActivity(
            context,
            CODE,
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, NOTIFY_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("File today's photos")
            .setContentText("Swipe each one: left to delete, up to leave it, right to file it.")
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(NOTIFY_CHANNEL, 1, notification)
        } catch (e: Exception) {
            // Notifications are off: the app still asks when it is opened.
        }
    }
}

/** The day's ask, then the next day's set; after a restart, set again. */
class PhotoFilerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_ASK) PhotoFiler.ask(context)
        PhotoFiler.schedule(context)
    }

    companion object {
        const val ACTION_ASK = "org.unifiedhub.truly_files.PHOTO_FILER_ASK"
    }
}
