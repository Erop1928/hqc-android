package one.hqc.app

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat

/**
 * The WebView of the client. It takes rich content from the keyboard (an image or a GIF that
 * Gboard inserts from its clipboard or its stickers), which a plain WebView refuses: the content
 * goes to [onContent] and from there into the composer as an attachment.
 */
class HubWebView(context: Context) : WebView(context) {
    /** The inserted content's address, its type, and what releases the read permission once it is copied. */
    var onContent: ((Uri, String?, () -> Unit) -> Unit)? = null

    /** Called when "Quote" in the selection menu found no Quote button (the text is not in a message). */
    var onQuoteMissed: (() -> Unit)? = null

    /** The selection menu gets "Quote" first, as the right-click menu has it on a computer: it
     *  presses the client's Quote button over the composer, which puts the selected text into the
     *  message as a quote. */
    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
        super.startActionMode(QuoteCallback(callback), type)

    private inner class QuoteCallback(private val inner: ActionMode.Callback) : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            val ok = inner.onCreateActionMode(mode, menu)
            menu.add(Menu.NONE, QUOTE, 0, R.string.quote).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            return ok
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val changed = inner.onPrepareActionMode(mode, menu)
            if (menu.findItem(QUOTE) == null) {
                menu.add(Menu.NONE, QUOTE, 0, R.string.quote).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                return true
            }
            return changed
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != QUOTE) return inner.onActionItemClicked(mode, item)
            evaluateJavascript(QUOTE_SCRIPT) { found ->
                if (found != "true") onQuoteMissed?.invoke()
                mode.finish()
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) = inner.onDestroyActionMode(mode)

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            if (inner is ActionMode.Callback2) inner.onGetContentRect(mode, view, outRect)
            else super.onGetContentRect(mode, view, outRect)
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs) ?: return null
        EditorInfoCompat.setContentMimeTypes(outAttrs, arrayOf("image/*", "video/*"))
        return InputConnectionCompat.createWrapper(ic, outAttrs) { info, flags, _ ->
            if (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0) {
                runCatching { info.requestPermission() }.onFailure { return@createWrapper false }
            }
            val mime = if (info.description.mimeTypeCount > 0) info.description.getMimeType(0) else null
            val handler = onContent ?: return@createWrapper false
            handler(info.contentUri, mime) { runCatching { info.releasePermission() } }
            true
        }
    }

    private companion object {
        const val QUOTE = 0x71c0
        // The button takes the text on its press, before the click clears the selection.
        const val QUOTE_SCRIPT = """(() => {
  const b = document.querySelector('.btn-quote');
  if (!b) return false;
  b.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'touch' }));
  b.click();
  return true;
})()"""
    }
}
