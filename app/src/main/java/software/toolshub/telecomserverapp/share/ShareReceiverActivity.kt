package software.toolshub.telecomserverapp.share

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import software.toolshub.telecomserverapp.TelecomApp

/**
 * "Share" → Telecom server: a wallet app receipt (bKash's share picture, or a
 * screenshot from the gallery) goes to the server, where it waits in POS →
 * "Shared receipts" for staff to add as an entry. No screen: copies, queues, closes.
 */
class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = TelecomApp.of(this)
        if (!app.store.signedIn) {
            Toast.makeText(this, "Sign in to the Telecom app first", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val uris = sharedUris(intent)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        // The app that shared it (bKash shares as itself): tells the server whose receipt this is.
        val pkg = referrer?.takeIf { it.scheme == "android-app" }?.host?.takeIf { it != packageName }

        lifecycleScope.launch {
            // Copy while the share's read permission lasts (it ends when this screen closes).
            val kept = ProofOutbox.add(applicationContext, uris, text, pkg)
            if (kept > 0) {
                Toast.makeText(applicationContext, "Sending the receipt to the server…", Toast.LENGTH_SHORT).show()
                ProofOutbox.sendSoon(applicationContext)
            } else {
                Toast.makeText(applicationContext, "Nothing to send (no picture, or bigger than 8 MB)", Toast.LENGTH_LONG).show()
            }
            finish()
        }
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent): List<Uri> {
        val list = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> (intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri)?.let { list.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)?.forEach { p -> (p as? Uri)?.let { list.add(it) } }
        }
        if (list.isEmpty()) {
            intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { list.add(it) } }
        }
        return list.distinct().take(5)
    }
}
