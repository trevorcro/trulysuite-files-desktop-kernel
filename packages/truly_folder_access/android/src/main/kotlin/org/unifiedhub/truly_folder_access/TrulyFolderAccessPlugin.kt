package org.unifiedhub.truly_folder_access

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * Folders the user chose in Android's folder chooser, and everything done
 * in them (2026-12-13; the chooser, the grant and the reading moved here
 * from truly_folder_media, so Truly Suite Files' folders from other apps
 * and the chat tray's screenshots share one copy). ACTION_OPEN_DOCUMENT_TREE
 * hands back a grant on that one folder, kept across restarts with
 * takePersistableUriPermission (read, and write when asked); everything is
 * done through the Storage Access Framework (DocumentsContract), which
 * needs no manifest permission. A cloud app that offers folders there
 * (OneDrive, Dropbox, Nextcloud...) does the network itself.
 *
 * trulysuite/folder_access:
 *   pick {initial: [relative paths], write}  the chooser, opened at the first
 *                                           initial folder there; {uri, name,
 *                                           write} or null
 *   persisted                               [{uri, read, write}] still granted
 *                                           and still there
 *   release {uri}                           the grant given back
 *   children {tree, parent?}                a folder's documents (the tree's
 *                                           own folder when no parent id)
 *   document {tree, id?}                    one document (the tree's folder)
 *   thumbnail {uri, size}                   JPEG bytes, or null
 *   videoLength {uri}                       milliseconds, or null
 *   copyOut {uri, to}                       the document copied to a file path
 *   cacheCopy {uri, name, folder}           a copy in the cache's folder (a day)
 *   copyIn {tree, parent, path, name, mime} a file copied in; the new document
 *   createFolder {tree, parent, name}       a new folder; the new document
 *   rename {uri, name}                      the renamed document's uri
 *   delete {uri}                            true when deleted
 * A document is {id, uri, name, mime, modified, size, folder, canWrite,
 * canDelete, canRename, canAdd}.
 */
class TrulyFolderAccessPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener {

    companion object {
        private const val CHANNEL = "trulysuite/folder_access"
        private const val CODE = 7452
        private const val STORAGE = "com.android.externalstorage.documents"
        private val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
        )
    }

    private var channel: MethodChannel? = null
    private var context: Context? = null
    private var binding: ActivityPluginBinding? = null
    private var pending: MethodChannel.Result? = null
    private var pendingWrite = false
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        context = engine.applicationContext
        channel = MethodChannel(engine.binaryMessenger, CHANNEL).also {
            it.setMethodCallHandler { call, result -> handle(call, result) }
        }
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        context = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onDetachedFromActivity() {
        binding?.removeActivityResultListener(this)
        binding = null
    }

    private fun uriArg(call: MethodCall, name: String = "uri"): Uri =
        Uri.parse(call.argument<String>(name) ?: throw IllegalArgumentException("no $name"))

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val ctx = context ?: return result.error("folder_access", "no context", null)
        when (call.method) {
            "pick" -> pick(
                call.argument<List<String>>("initial") ?: emptyList(),
                call.argument<Boolean>("write") ?: false,
                result,
            )
            "persisted" -> background(result) { persisted(ctx) }
            "release" -> {
                val uri = uriArg(call)
                for (flag in listOf(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )) {
                    try {
                        ctx.contentResolver.releasePersistableUriPermission(uri, flag)
                        break
                    } catch (e: Exception) {
                    }
                }
                result.success(true)
            }
            "children" -> background(result) {
                val tree = uriArg(call, "tree")
                children(ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree))
            }
            "document" -> background(result) {
                val tree = uriArg(call, "tree")
                document(ctx, tree, call.argument<String>("id") ?: DocumentsContract.getTreeDocumentId(tree))
            }
            "thumbnail" -> background(result) { thumbnail(ctx, uriArg(call), call.argument<Int>("size") ?: 192) }
            "videoLength" -> background(result) { videoLength(ctx, uriArg(call)) }
            "copyOut" -> background(result) {
                copyOut(ctx, uriArg(call), File(call.argument<String>("to") ?: throw IllegalArgumentException("no to")))
            }
            "cacheCopy" -> background(result) {
                cacheCopy(ctx, uriArg(call), call.argument<String>("name") ?: "file", call.argument<String>("folder") ?: "folder_access")
            }
            "copyIn" -> background(result) {
                val tree = uriArg(call, "tree")
                copyIn(
                    ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree),
                    File(call.argument<String>("path") ?: throw IllegalArgumentException("no path")),
                    call.argument<String>("name") ?: "file",
                    call.argument<String>("mime") ?: "application/octet-stream",
                )
            }
            "createFolder" -> background(result) {
                val tree = uriArg(call, "tree")
                createFolder(ctx, tree, call.argument<String>("parent") ?: DocumentsContract.getTreeDocumentId(tree), call.argument<String>("name") ?: "New folder")
            }
            "rename" -> background(result) {
                DocumentsContract.renameDocument(ctx.contentResolver, uriArg(call), call.argument<String>("name") ?: throw IllegalArgumentException("no name"))?.toString()
            }
            "delete" -> background(result) { DocumentsContract.deleteDocument(ctx.contentResolver, uriArg(call)) }
            else -> result.notImplemented()
        }
    }

    private fun background(result: MethodChannel.Result, block: () -> Any?) {
        io.execute {
            val answer = try {
                Result.success(block())
            } catch (e: Exception) {
                Result.failure(e)
            }
            main.post {
                answer.fold(
                    { result.success(it) },
                    { result.error("folder_access", it.message ?: it.javaClass.simpleName, null) },
                )
            }
        }
    }

    // ----------------------------------------------------------------- grant

    private fun pick(initial: List<String>, write: Boolean, result: MethodChannel.Result) {
        val activity: Activity = binding?.activity ?: return result.success(null)
        if (pending != null) return result.success(null)
        var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        if (write) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(flags)
            val root = Environment.getExternalStorageDirectory()
            val folder = initial.firstOrNull { File(root, it).isDirectory } ?: initial.firstOrNull()
            if (folder != null && Build.VERSION.SDK_INT >= 26) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(STORAGE, "primary:$folder"),
                )
            }
        }
        pending = result
        pendingWrite = write
        try {
            activity.startActivityForResult(intent, CODE)
        } catch (e: Exception) {
            pending = null
            result.success(null)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != CODE) return false
        val result = pending ?: return true
        pending = null
        val tree = data?.data
        val ctx = context
        if (resultCode != Activity.RESULT_OK || tree == null || ctx == null) {
            result.success(null)
            return true
        }
        // Write where asked and given; else read only (a provider may give
        // no write: the folder is then shown read-only).
        var write = false
        try {
            if (pendingWrite) {
                ctx.contentResolver.takePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                write = true
            }
        } catch (e: Exception) {
        }
        if (!write) {
            try {
                ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                result.success(null)
                return true
            }
        }
        result.success(mapOf("uri" to tree.toString(), "name" to folderName(ctx, tree), "write" to write))
        return true
    }

    /** The folder's own name from its provider, else "Screenshots" for primary:Pictures/Screenshots. */
    private fun folderName(ctx: Context, tree: Uri): String {
        try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            ctx.contentResolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.takeIf { n -> n.isNotEmpty() }?.let { n -> return n }
            }
        } catch (e: Exception) {
        }
        return try {
            DocumentsContract.getTreeDocumentId(tree).substringAfter(':').trimEnd('/')
                .substringAfterLast('/').ifEmpty { "Folder" }
        } catch (e: Exception) {
            "Folder"
        }
    }

    /** Granted trees whose folder can still be read (gone or revoked: left out). */
    private fun persisted(ctx: Context): List<Map<String, Any>> =
        ctx.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .filter { p ->
                try {
                    val tree = p.uri
                    val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    ctx.contentResolver.query(doc, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
                        ?.use { it.moveToFirst() } == true
                } catch (e: Exception) {
                    false
                }
            }
            .map { mapOf("uri" to it.uri.toString(), "read" to it.isReadPermission, "write" to it.isWritePermission) }

    // ------------------------------------------------------------------ read

    private fun row(tree: Uri, c: Cursor): Map<String, Any?> {
        val id = c.getString(0)
        val mime = c.getString(2) ?: "application/octet-stream"
        val flags = if (c.isNull(5)) 0 else c.getInt(5)
        return mapOf(
            "id" to id,
            "uri" to DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(),
            "name" to (c.getString(1) ?: "file"),
            "mime" to mime,
            "modified" to (if (c.isNull(3)) 0L else c.getLong(3)),
            "size" to (if (c.isNull(4)) 0L else c.getLong(4)),
            "folder" to (mime == Document.MIME_TYPE_DIR),
            "canWrite" to ((flags and Document.FLAG_SUPPORTS_WRITE) != 0),
            "canDelete" to ((flags and Document.FLAG_SUPPORTS_DELETE) != 0),
            "canRename" to ((flags and Document.FLAG_SUPPORTS_RENAME) != 0),
            "canAdd" to ((flags and Document.FLAG_DIR_SUPPORTS_CREATE) != 0),
        )
    }

    private fun children(ctx: Context, tree: Uri, parent: String): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            while (c.moveToNext()) out += row(tree, c)
        }
        return out
    }

    private fun document(ctx: Context, tree: Uri, id: String): Map<String, Any?>? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        ctx.contentResolver.query(uri, COLUMNS, null, null, null)?.use { c ->
            if (c.moveToFirst()) return row(tree, c)
        }
        return null
    }

    private fun thumbnail(ctx: Context, uri: Uri, size: Int): ByteArray? {
        val provided: Bitmap? = try {
            DocumentsContract.getDocumentThumbnail(ctx.contentResolver, uri, Point(size, size), null)
        } catch (e: Exception) {
            null
        }
        val bitmap = provided ?: decodeSmall(ctx, uri, size) ?: return null
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** No thumbnail from the folder's provider: a photo decoded small, a video's frame. */
    private fun decodeSmall(ctx: Context, uri: Uri, size: Int): Bitmap? {
        val mime = try {
            ctx.contentResolver.getType(uri) ?: ""
        } catch (e: Exception) {
            ""
        }
        if (mime.startsWith("video/")) {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(ctx, uri)
                val frame = retriever.getFrameAtTime(0) ?: return null
                scaled(frame, size)
            } catch (e: Exception) {
                null
            } finally {
                retriever.release()
            }
        }
        if (!mime.startsWith("image/")) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?.let { scaled(it, size) }
        } catch (e: Exception) {
            null
        }
    }

    private fun scaled(bitmap: Bitmap, size: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= size * 2) return bitmap
        val f = size * 2f / longest
        val small = Bitmap.createScaledBitmap(bitmap, (bitmap.width * f).toInt().coerceAtLeast(1), (bitmap.height * f).toInt().coerceAtLeast(1), true)
        if (small != bitmap) bitmap.recycle()
        return small
    }

    private fun videoLength(ctx: Context, uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(ctx, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (e: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    // ----------------------------------------------------------------- write

    private fun copyOut(ctx: Context, uri: Uri, to: File): String {
        to.parentFile?.mkdirs()
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            to.outputStream().use { input.copyTo(it) }
        } ?: throw IllegalStateException("cannot read $uri")
        return to.absolutePath
    }

    private fun cacheCopy(ctx: Context, uri: Uri, name: String, folder: String): String {
        val dir = File(ctx.cacheDir, folder.replace(Regex("[\\\\/:*?\"<>|.]"), "_")).apply { mkdirs() }
        // Copies made a day ago and more are not needed again.
        val dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        dir.listFiles()?.forEach { if (it.lastModified() < dayAgo) it.delete() }
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "file" }
        return copyOut(ctx, uri, File(dir, "${System.currentTimeMillis()}_$safe"))
    }

    private fun copyIn(ctx: Context, tree: Uri, parent: String, from: File, name: String, mime: String): Map<String, Any?>? {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
        val made = DocumentsContract.createDocument(ctx.contentResolver, folder, mime, name)
            ?: throw IllegalStateException("the folder made no file")
        try {
            ctx.contentResolver.openOutputStream(made, "w")?.use { out ->
                from.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("cannot write $made")
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(ctx.contentResolver, made)
            } catch (ignored: Exception) {
            }
            throw e
        }
        return document(ctx, tree, DocumentsContract.getDocumentId(made))
    }

    private fun createFolder(ctx: Context, tree: Uri, parent: String, name: String): Map<String, Any?>? {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
        val made = DocumentsContract.createDocument(ctx.contentResolver, folder, Document.MIME_TYPE_DIR, name)
            ?: throw IllegalStateException("the folder made no folder")
        return document(ctx, tree, DocumentsContract.getDocumentId(made))
    }
}
