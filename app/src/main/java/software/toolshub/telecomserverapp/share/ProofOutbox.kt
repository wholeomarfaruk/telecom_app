package software.toolshub.telecomserverapp.share

import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import software.toolshub.telecomserverapp.TelecomApp
import software.toolshub.telecomserverapp.agent.AgentState
import software.toolshub.telecomserverapp.net.ApiResult
import software.toolshub.telecomserverapp.util.parseObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.resume

/**
 * Wallet app receipts shared to this app ("Share" on the bKash / Nagad receipt, or a
 * screenshot shared from the gallery), waiting for the server (POST /phone/proof).
 *
 * Each one is a picture (proof_outbox/<id>.img) + its details (<id>.json), kept in
 * files so nothing is lost while offline. Before sending, the picture is read on the
 * phone with ML Kit (free, offline; English letters and digits only — the TrxID and
 * the numbers); the server reads the Bangla words in the admin's browser.
 */
object ProofOutbox {

    private const val MAX_BYTES = 8L * 1024 * 1024
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun dir(context: Context) = File(context.filesDir, "proof_outbox").apply { mkdirs() }

    /**
     * Copy what was shared (the permission to read it ends with the share screen) and queue it.
     * Returns how many were kept.
     */
    suspend fun add(context: Context, uris: List<Uri>, text: String?, pkg: String?): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            val now = System.currentTimeMillis()
            val items: List<Uri?> = uris.ifEmpty { if (text.isNullOrBlank()) emptyList() else listOf(null) }
            var kept = 0
            items.forEachIndexed { i, uri ->
                val id = "share-$now-$i-${(100000..999999).random()}"
                if (uri != null) {
                    val img = File(dir(context), "$id.img")
                    val ok = runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input -> img.outputStream().use { out -> copyLimited(input, out) } } ?: false
                    }.getOrDefault(false)
                    if (!ok) {
                        img.delete()
                        return@forEachIndexed
                    }
                }
                val meta = buildJsonObject {
                    put("id", id)
                    pkg?.let { put("package", it) }
                    if (i == 0) text?.trim()?.takeIf { it.isNotEmpty() }?.let { put("text", it.take(5000)) }
                    put("shared_at", now)
                    uri?.let { put("mime", context.contentResolver.getType(it) ?: "image/png") }
                }
                File(dir(context), "$id.json").writeText(meta.toString())
                kept++
            }
            kept
        }
    }

    /** Send now, in the background (the share screen is already closed), and say how it went. */
    fun sendSoon(context: Context) {
        val app = context.applicationContext
        scope.launch {
            withTimeoutOrNull(90_000) { flush(app) }
            val left = withContext(Dispatchers.IO) { dir(app).listFiles { f -> f.name.endsWith(".json") }?.size ?: 0 }
            withContext(Dispatchers.Main) {
                Toast.makeText(app, if (left == 0) "Receipt sent to the server ✓" else "Saved — will send when the server is reachable", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Send what is waiting, oldest first. Stops at the first one the server can't take now. */
    suspend fun flush(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            val api = TelecomApp.of(context).api
            val waiting = dir(context).listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name } ?: return@withLock
            for (metaFile in waiting) {
                val id = metaFile.name.removeSuffix(".json")
                val image = File(dir(context), "$id.img").takeIf { it.exists() }
                var meta = parseObject(runCatching { metaFile.readText() }.getOrNull())
                if (meta == null) {
                    metaFile.delete(); image?.delete(); continue
                }
                if (image != null && meta["ocr"] == null) {
                    meta = JsonObject(meta + ("ocr" to JsonPrimitive(readText(context, image).orEmpty().take(5000))))
                    metaFile.writeText(meta.toString())
                }
                when (val r = api.proof(meta, image)) {
                    is ApiResult.Ok -> {
                        metaFile.delete(); image?.delete()
                        AgentState.log("Shared receipt sent")
                    }
                    is ApiResult.Fail -> {
                        if (r.status == 422) {
                            // Not a picture the server takes: drop it, don't block the rest.
                            metaFile.delete(); image?.delete()
                            AgentState.log("Shared receipt refused: ${r.message}")
                        } else {
                            return@withLock   // offline / not approved yet / signed out: keep for later
                        }
                    }
                }
            }
        }
    }

    /** ML Kit, on the phone: the text of the picture, or null when it can't be read. */
    private suspend fun readText(context: Context, file: File): String? = runCatching {
        val image = InputImage.fromFilePath(context, Uri.fromFile(file))
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine<String?> { cont ->
                    recognizer.process(image)
                        .addOnSuccessListener { cont.resume(it.text) }
                        .addOnFailureListener { cont.resume(null) }
                }
            }
        } finally {
            recognizer.close()
        }
    }.getOrNull()

    /** Copy up to MAX_BYTES; false when the file is bigger. */
    private fun copyLimited(input: InputStream, out: OutputStream): Boolean {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total > 0
            total += n
            if (total > MAX_BYTES) return false
            out.write(buffer, 0, n)
        }
    }
}
