package org.unifiedhub.truly_open_file

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * Our own FileProvider (the user asked, 2026-10-26), a subclass so the
 * merged manifest never mixes it up with an app's own androidx
 * FileProvider entry. Authority "<applicationId>.trulyopenfile", folders in
 * res/xml/truly_open_file_paths.xml.
 */
class TrulyOpenFileProvider : FileProvider()

/**
 * Opens a local file in whatever app opens that kind of file (the user
 * asked, 2026-10-26: open_filex declared READ_MEDIA_IMAGES / VIDEO / AUDIO,
 * which Google Play refuses in an app that is not a gallery or file
 * manager). ACTION_VIEW on a content:// link from [TrulyOpenFileProvider],
 * with FLAG_GRANT_READ_URI_PERMISSION for that one file; with no default
 * app for the type, Android's own chooser asks which. No permission.
 *
 * Channel "trulysuite/open_file", method "open" {path, mimeType?} answers
 * {type, message}: type is done, noAppToOpen, fileNotFound or error (the
 * Dart side's OpenFileResultType names).
 */
class TrulyOpenFilePlugin : FlutterPlugin, ActivityAware, MethodChannel.MethodCallHandler {
    private var channel: MethodChannel? = null
    private var context: Context? = null
    private var activity: Activity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "trulysuite/open_file").also {
            it.setMethodCallHandler(this)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        context = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivity() {
        activity = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != "open") {
            result.notImplemented()
            return
        }
        val path = call.argument<String>("path").orEmpty()
        val asked = call.argument<String>("mimeType")
        result.success(open(path, asked))
    }

    private fun answer(type: String, message: String) = mapOf("type" to type, "message" to message)

    private fun open(path: String, asked: String?): Map<String, String> {
        val app = context ?: return answer("error", "Not ready.")
        val file = File(path)
        if (path.isEmpty() || !file.isFile) {
            return answer("fileNotFound", "The file is not there: $path")
        }
        val mime = mimeOf(file, asked)
        val uri = try {
            FileProvider.getUriForFile(app, "${app.packageName}.trulyopenfile", file)
        } catch (e: IllegalArgumentException) {
            // A folder truly_open_file_paths.xml does not cover.
            return answer("error", "This file cannot be handed to another app: ${e.message}")
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            // ClipData too, so the grant also reaches the app picked in the
            // chooser on every Android version.
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val from = activity
        return try {
            if (from != null) {
                from.startActivity(intent)
            } else {
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            answer("done", "done")
        } catch (e: ActivityNotFoundException) {
            answer("noAppToOpen", "No app opens $mime files.")
        } catch (e: SecurityException) {
            answer("error", e.message ?: "Not allowed to open it.")
        }
    }

    /**
     * The type asked for, unless it is missing or says nothing
     * (application/octet-stream); then guessed from the extension, else
     * any type.
     */
    private fun mimeOf(file: File, asked: String?): String {
        val given = asked?.trim()?.lowercase().orEmpty()
        if (given.isNotEmpty() && given != "application/octet-stream" && given.contains('/')) {
            return given
        }
        val ext = file.extension.lowercase()
        val guessed = if (ext.isEmpty()) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        return guessed ?: if (given.isNotEmpty()) given else "*/*"
    }
}
