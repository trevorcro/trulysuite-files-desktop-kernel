package org.unifiedhub.truly_files

import android.content.Context
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.Executors

/**
 * Smaller screenshots' channel (ScreenshotShrinker; the user asked,
 * 2026-11-09):
 *
 *   trulysuite/smaller_screenshots
 *     settings()                      -> {new, level, keep}
 *     setSettings({new, level, keep})    new ones watched (or not) at once
 *     sample({level})                 -> {count, bytes, estimate (bytes
 *                                        after, worked out from up to 20),
 *                                        before (a screenshot's path),
 *                                        after (its WebP, in the cache),
 *                                        beforeBytes, afterBytes}
 *     start() / stop()                   the ones already on the phone
 *     progress()                      -> ShrinkService's, or the last run's
 *     trash()                         -> {count, bytes, until}
 *     emptyTrash() / restoreAll()     -> how many
 */
object ScreenshotChannel {
    const val CHANNEL = "trulysuite/smaller_screenshots"
    private val worker = Executors.newSingleThreadExecutor()

    fun register(context: Context, messenger: BinaryMessenger) {
        val app = context.applicationContext
        // Originals past their week go at each start.
        worker.execute { runCatching { ScreenshotShrinker.emptyDue() } }
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            fun background(work: () -> Any?) {
                worker.execute {
                    val answer = try {
                        work()
                    } catch (e: Throwable) {
                        null
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post { result.success(answer) }
                }
            }
            when (call.method) {
                "settings" -> result.success(
                    mapOf(
                        "new" to ScreenshotShrinker.newOn(app),
                        "level" to ScreenshotShrinker.level(app),
                        "keep" to ScreenshotShrinker.keepOriginals(app),
                    ),
                )
                "setSettings" -> {
                    val edit = ScreenshotShrinker.prefs(app).edit()
                    call.argument<Boolean>("new")?.let {
                        edit.putBoolean("new", it)
                        // Only those taken from now on: the rest are the big run's.
                        if (it && !ScreenshotShrinker.newOn(app)) edit.putLong("newSince", System.currentTimeMillis())
                    }
                    call.argument<String>("level")?.let { edit.putString("level", it) }
                    call.argument<Boolean>("keep")?.let { edit.putBoolean("keep", it) }
                    edit.commit()
                    ScreenshotShrinker.watchNew(app)
                    result.success(null)
                }
                "sample" -> background { sample(app, call.argument<String>("level") ?: ScreenshotShrinker.level(app)) }
                // Fast (the user asked, 2026-11-10: the page waited 8 s for
                // all 20): how many and how big, at once; then one sample
                // at a time, the first being the preview.
                "stats" -> background { stats(app) }
                "sampleOne" -> background {
                    sampleOne(
                        app,
                        call.argument<String>("level") ?: ScreenshotShrinker.level(app),
                        call.argument<Int>("index") ?: 0,
                    )
                }
                "start" -> {
                    ScreenshotShrinker.startAll(app)
                    result.success(null)
                }
                "stop" -> {
                    ScreenshotShrinker.stopAll()
                    result.success(null)
                }
                "progress" -> {
                    val now = ScreenshotShrinker.progress
                    // Refused: said so, not the last run's figures.
                    if (now["running"] == true || now["refused"] == true) {
                        result.success(now)
                    } else {
                        val last = ScreenshotShrinker.prefs(app).getString("last", null)
                        result.success(
                            last?.let { runCatching { jsonToMap(org.json.JSONObject(it)) }.getOrNull() } ?: now,
                        )
                    }
                }
                "trash" -> background { ScreenshotShrinker.trashState() }
                "emptyTrash" -> background { ScreenshotShrinker.emptyDue(all = true) }
                "restoreAll" -> background { ScreenshotShrinker.restoreAll(app) }
                else -> result.notImplemented()
            }
        }
    }

    /** The screenshots, read again at most every 30 s (a sample run reads them 21 times). */
    private var shots: List<ScreenshotShrinker.Shot> = emptyList()
    private var shotsAt = 0L

    /** level|index -> one sample's {before, after, beforeBytes, afterBytes}. */
    private val samples = HashMap<String, Map<String, Any?>>()

    private fun shotsOf(context: Context): List<ScreenshotShrinker.Shot> {
        val now = System.currentTimeMillis()
        if (now - shotsAt > 30_000) {
            shots = ScreenshotShrinker.screenshots(context)
            shotsAt = now
            samples.clear()
        }
        return shots
    }

    private fun stats(context: Context): Map<String, Any?> {
        val all = shotsOf(context)
        return mapOf("count" to all.size, "bytes" to all.sumOf { it.bytes }, "samples" to minOf(20, all.size))
    }

    /**
     * Sample [index] of up to 20 spread over all the screenshots, at
     * [level]: the original's path and size, its WebP (in the cache) and
     * size. Kept, so a level picked again shows at once.
     */
    private fun sampleOne(context: Context, level: String, index: Int): Map<String, Any?>? {
        val all = shotsOf(context)
        if (all.isEmpty()) return null
        val n = minOf(20, all.size)
        if (index !in 0 until n) return null
        samples["$level|$index"]?.let { return it }
        val shot = all[index * (all.size / n)]
        val encoded = ScreenshotShrinker.encode(shot.file, level) ?: return mapOf("failed" to true)
        val file = File(context.cacheDir, "smaller_${level}_$index.webp").apply { writeBytes(encoded) }
        val result = mapOf(
            "before" to shot.file.path,
            "after" to file.path,
            "beforeBytes" to shot.file.length(),
            "afterBytes" to minOf(file.length(), shot.file.length()),
        )
        samples["$level|$index"] = result
        return result
    }

    private fun jsonToMap(o: org.json.JSONObject): Map<String, Any?> =
        o.keys().asSequence().associateWith { o.opt(it) }

    private fun sample(context: Context, level: String): Map<String, Any?> {
        val shots = ScreenshotShrinker.screenshots(context)
        val bytes = shots.sumOf { it.bytes }
        if (shots.isEmpty()) return mapOf("count" to 0, "bytes" to 0L, "estimate" to 0L)
        // Up to 20, spread over all of them.
        val step = maxOf(1, shots.size / 20)
        val picked = shots.filterIndexed { i, _ -> i % step == 0 }.take(20)
        var before = 0L
        var after = 0L
        var preview: File? = null
        var previewOf: ScreenshotShrinker.Shot? = null
        for (shot in picked) {
            val encoded = ScreenshotShrinker.encode(shot.file, level) ?: continue
            before += shot.file.length()
            after += minOf(encoded.size.toLong(), shot.file.length())
            if (preview == null) {
                preview = File(context.cacheDir, "smaller_preview_$level.webp").apply { writeBytes(encoded) }
                previewOf = shot
            }
        }
        val ratio = if (before > 0) after.toDouble() / before else 1.0
        return mapOf(
            "count" to shots.size,
            "bytes" to bytes,
            "estimate" to (bytes * ratio).toLong(),
            "before" to previewOf?.file?.path,
            "after" to preview?.path,
            "beforeBytes" to (previewOf?.file?.length() ?: 0L),
            "afterBytes" to (preview?.length() ?: 0L),
        )
    }
}
