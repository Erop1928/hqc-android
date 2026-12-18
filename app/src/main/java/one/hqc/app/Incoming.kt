package one.hqc.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/**
 * Files that come from outside the page's own file picker (Share → hqc, the clipboard, an image
 * the keyboard inserts): copied into the app's cache, served to the page on the hub's own origin
 * under [PREFIX], and handed to the open composer as a paste of files, which the client takes as
 * it takes a pasted screenshot.
 */
class Incoming(private val context: Context) {
    class Item(val id: String, val file: File, val mime: String)

    private val items = HashMap<String, Item>()
    private val dir = File(context.cacheDir, "incoming")

    /** Copies [uri] into the cache, on a background thread. Null when it cannot be read. */
    fun copy(uri: Uri, mimeHint: String? = null): Item? {
        val resolver = context.contentResolver
        var name: String? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        }
        val mime = resolver.getType(uri) ?: mimeHint?.takeIf { !it.contains('*') }
            ?: name?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.substringAfterLast('.', "").lowercase()) }
            ?: "application/octet-stream"
        if (name.isNullOrBlank()) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            name = "file-${System.currentTimeMillis()}" + (ext?.let { ".$it" } ?: "")
        }
        val id = UUID.randomUUID().toString()
        val file = File(File(dir, id).apply { mkdirs() }, name!!.replace('/', '_'))
        return try {
            (resolver.openInputStream(uri) ?: return null).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            Item(id, file, mime).also { synchronized(items) { items[id] = it } }
        } catch (e: Exception) {
            null
        }
    }

    /** A FileProvider address of a copied file, for the page's own file picker. */
    fun contentUri(item: Item): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", item.file)

    /** The page's request for `PREFIX<id>`: the file, or null for any other address. */
    fun serve(path: String): WebResourceResponse? {
        if (!path.startsWith(PREFIX)) return null
        val item = synchronized(items) { items[path.removePrefix(PREFIX)] }
            ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
        return WebResourceResponse(item.mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), FileInputStream(item.file))
    }

    /** Drops what the last launch left behind. */
    fun clear() {
        dir.deleteRecursively()
        File(context.cacheDir, "open").deleteRecursively()
    }

    companion object {
        const val PREFIX = "/__hqc_native/file/"

        /**
         * The script that puts [items] into the composer: it fetches each file from the app, waits
         * for the composer's field (a session the user opens next is fine), and dispatches a paste
         * of the files on it. `window.hqcAndroid.noComposer()` tells the app the field is not
         * on screen yet.
         */
        fun script(items: List<Item>): String {
            val list = JSONArray()
            for (it in items) list.put(JSONObject().put("id", it.id).put("name", it.file.name).put("type", it.mime))
            return """
                (async (items) => {
                  const files = await Promise.all(items.map(async (it) => {
                    const r = await fetch('$PREFIX' + it.id, { cache: 'no-store' });
                    return new File([await r.blob()], it.name, { type: it.type });
                  }));
                  const field = () => document.querySelector('textarea.composer-input');
                  let el = field();
                  if (!el) {
                    window.hqcAndroid && window.hqcAndroid.noComposer();
                    el = await new Promise((done) => {
                      const o = new MutationObserver(() => { const f = field(); if (f) { o.disconnect(); done(f); } });
                      o.observe(document.body, { childList: true, subtree: true });
                    });
                  }
                  const dt = new DataTransfer();
                  for (const f of files) dt.items.add(f);
                  el.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
                })($list);
            """.trimIndent()
        }
    }
}
