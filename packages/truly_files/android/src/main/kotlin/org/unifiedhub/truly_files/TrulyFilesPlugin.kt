package org.unifiedhub.truly_files

import android.app.Activity
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.PluginRegistry

/**
 * The Truly file and photo manager's Android side (the user asked,
 * 2026-10-21: packages/truly_files): `trustedmutuals/storage`
 * (PhotoFiler.kt), the Photo Filer's daily ask, Files' "All files access"
 * and the phone's storage roots, made with the activity once one is
 * attached; its permission questions answered here.
 *
 * The phone's photos, videos and audio themselves are truly_media's. The
 * same channel and calls as All In One's, so the Dart code is unchanged. An
 * app must not register both this plugin and its own copy.
 */
class TrulyFilesPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.RequestPermissionsResultListener {

    private var messenger: BinaryMessenger? = null
    private var binding: ActivityPluginBinding? = null
    private var permissions: Permissions? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
        // Smaller screenshots (2026-11-09): no activity needed.
        ScreenshotChannel.register(engine.applicationContext, engine.binaryMessenger)
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addRequestPermissionsResultListener(this)
        val messenger = messenger ?: return
        val asks = Permissions(binding.activity).also { permissions = it }
        PhotoFiler.register(binding.activity, messenger) { wanted, then ->
            asks.withPermissions(wanted, then)
        }
    }

    private fun detach() {
        binding?.removeRequestPermissionsResultListener(this)
        binding = null
        permissions = null
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean = this.permissions?.onResult(requestCode) ?: false
}

/**
 * Android's permission question, one at a time: [then] runs once it is
 * answered (or at once, when everything is allowed already).
 */
internal class Permissions(private val activity: Activity) {
    companion object {
        const val CODE = 7441
    }

    private var pending: (() -> Unit)? = null

    fun withPermissions(wanted: Array<String>, then: () -> Unit) {
        val askable = wanted.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (askable.isEmpty() || pending != null) {
            then()
            return
        }
        pending = then
        ActivityCompat.requestPermissions(activity, askable.toTypedArray(), CODE)
    }

    /** True when the answer was ours. */
    fun onResult(requestCode: Int): Boolean {
        if (requestCode != CODE) return false
        val waiting = pending
        pending = null
        waiting?.invoke()
        return true
    }
}
