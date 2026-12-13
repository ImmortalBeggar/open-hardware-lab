package com.openhwlab.core

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Open a URL outside the app, but never leave the user staring at a crash or a cryptic
 * "ActivityNotFoundException" when no browser is installed.
 *
 * Behavior:
 *   1. If a browser activity can resolve the intent, open it.
 *   2. Otherwise show a dialog that:
 *      - displays the URL in a selectable field (so it can be copied by hand),
 *      - offers to copy the URL to the clipboard,
 *      - suggests installing any browser (Chrome, Firefox, etc.).
 *
 * This keeps Ptilo usable on minimal devices that ship without a browser, and it is
 * the single place every "open in external browser" call should go through.
 */
object ExternalLinks {

    fun open(ctx: Context, url: String) {
        if (url.isBlank()) return
        val uri = Uri.parse(url)
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(ctx.packageManager) != null) {
            ctx.startActivity(intent)
            return
        }
        showNoBrowserDialog(ctx, url)
    }

    private fun showNoBrowserDialog(ctx: Context, url: String) {
        val dlg = AlertDialog.Builder(ctx)
        dlg.setTitle("No browser installed")
        dlg.setMessage(
            "Ptilo needs a browser to open:\n\n$url\n\n" +
                "Install any browser (Chrome, Firefox, etc.) and try again, or copy the link " +
                "below and open it on another device."
        )
        dlg.setPositiveButton("COPY LINK") { _, _ ->
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ptilo-link", url))
            OhlLog.i("ext", "copied url to clipboard")
            Toast.makeText(ctx, "Link copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        dlg.setNegativeButton("Dismiss", null)
        dlg.show()
    }
}
