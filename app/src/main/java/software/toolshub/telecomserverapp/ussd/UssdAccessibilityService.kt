package software.toolshub.telecomserverapp.ussd

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.channels.Channel

/** A USSD dialog as read from the screen. [text] never includes what is typed in the input box. */
data class UssdScreen(
    val text: String,
    val hasInput: Boolean,
    val windowId: Int,
    /** It has a dialog's own parts (OK / Cancel, message): not e.g. the screen of an incoming call. */
    val isDialog: Boolean = true,
)

/**
 * Reads and answers the phone's USSD dialogs (com.android.phone and the like).
 *
 * It does nothing unless a job is running ([listening]): the phone's own USSD use
 * and every other app are left alone. Dialog text goes to [screens]; [reply] types
 * into the dialog and presses Send; [closeDialog] ends the session.
 */
class UssdAccessibilityService : AccessibilityService() {

    /** Screens while a job runs; the engine reads them. */
    val screens = Channel<UssdScreen>(Channel.UNLIMITED)

    @Volatile
    var listening = false
        set(value) {
            field = value
            if (value) drain()
        }

    private val handler = Handler(Looper.getMainLooper())
    private val readNow = Runnable { readScreen()?.let { screens.trySend(it) } }

    override fun onServiceConnected() {
        super.onServiceConnected()
        current = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!listening) return
        val pkg = event.packageName?.toString() ?: return
        if (!isTelephony(pkg)) return
        // A dialog fires several events while it draws: read once it settles.
        handler.removeCallbacks(readNow)
        handler.postDelayed(readNow, SETTLE_MS)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (current === this) current = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (current === this) current = null
        handler.removeCallbacks(readNow)
        super.onDestroy()
    }

    fun drain() {
        while (screens.tryReceive().isSuccess) Unit
    }

    // ── Read ──────────────────────────────────────────────────────────

    /** The current USSD dialog, or null when none is up (or it is a "USSD code running…" spinner). */
    fun readScreen(): UssdScreen? {
        val root = dialogRoot() ?: return null
        val texts = mutableListOf<String>()
        var hasInput = false
        var hasProgress = false
        var isDialog = false

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 25) return
            val cls = node.className?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if (id in BUTTON_IDS || id == MESSAGE_ID) isDialog = true
            when {
                node.isEditable || cls.endsWith("EditText") -> hasInput = true          // never read what is typed (PIN)
                cls.endsWith("ProgressBar") -> hasProgress = true
                cls.endsWith("Button") || id in BUTTON_IDS -> Unit                        // Send / Cancel / OK
                else -> node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() && it !in texts }?.let(texts::add)
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)

        val text = texts.joinToString("\n")
        if (text.isBlank()) return null
        if (hasProgress && !hasInput && RUNNING.containsMatchIn(text)) return null   // still loading
        return UssdScreen(text, hasInput, root.windowId, isDialog || hasInput)
    }

    /**
     * Is a USSD dialog up, also the "USSD code running…" one that [readScreen] skips?
     * The dialer app itself or a call screen is not one.
     */
    fun dialogUp(): Boolean {
        val root = dialogRoot() ?: return false
        return findNode(root) { node ->
            node.viewIdResourceName.orEmpty().let { it in BUTTON_IDS || it == MESSAGE_ID } ||
                node.className?.toString()?.endsWith("ProgressBar") == true
        } != null
    }

    private fun dialogRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { isTelephony(it.packageName?.toString()) }?.let { return it }
        // Some phones show the USSD dialog in a window that isn't the "active" one.
        return runCatching { windows }.getOrNull().orEmpty()
            .mapNotNull { it.root }
            .firstOrNull { isTelephony(it.packageName?.toString()) }
    }

    // ── Act ───────────────────────────────────────────────────────────

    /** Type [value] into the dialog's box. False when there is no box. */
    fun type(value: String): Boolean {
        val root = dialogRoot() ?: return false
        val input = findNode(root) { it.isEditable || it.className?.toString()?.endsWith("EditText") == true } ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Press the dialog's Send / Reply / OK. False when there is none. */
    fun pressSend(): Boolean {
        val root = dialogRoot() ?: return false
        val button = root.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull { it.isEnabled }
            ?: findNode(root) { node -> node.isClickable && node.text?.toString()?.trim()?.let { SEND.matches(it) } == true }
        return button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    /** End the USSD session: Cancel when it waits for input (never its Send), else OK. */
    fun closeDialog(): Boolean {
        val root = dialogRoot() ?: return false
        val hasInput = findNode(root) { it.isEditable } != null
        val ids = if (hasInput) listOf("android:id/button2") else listOf("android:id/button1", "android:id/button2")
        for (id in ids) {
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isEnabled }?.let {
                if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        val byText = findNode(root) { node -> node.isClickable && node.text?.toString()?.trim()?.let { (if (hasInput) CANCEL else CLOSE).matches(it) } == true }
        if (byText?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
        // Still a telephony window on top: Back closes it.
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun findNode(root: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var seen = 0
        while (queue.isNotEmpty() && seen++ < 500) {
            val node = queue.removeFirst()
            if (test(node)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return null
    }

    companion object {
        @Volatile
        var current: UssdAccessibilityService? = null
            private set

        private const val SETTLE_MS = 400L
        private val BUTTON_IDS = setOf("android:id/button1", "android:id/button2", "android:id/button3")
        private const val MESSAGE_ID = "android:id/message"
        private val RUNNING = Regex("(?i)ussd|running|please wait|loading|sending|চলছে|অপেক্ষা")
        private val SEND = Regex("(?i)send|reply|ok|submit|yes|next|পাঠান|পাঠাও|ঠিক আছে|জমা দিন")
        private val CANCEL = Regex("(?i)cancel|dismiss|close|বাতিল")
        private val CLOSE = Regex("(?i)cancel|ok|dismiss|close|বাতিল|ঠিক আছে")

        /** Phone / dialer / telecom packages of stock Android and the big brands. */
        fun isTelephony(pkg: String?): Boolean {
            val p = pkg?.lowercase() ?: return false
            return p == "android" || p.contains("phone") || p.contains("telephony") ||
                p.contains("telecom") || p.contains("dialer") || p.contains("ussd") || p.contains("stk")
        }

        /** Is "USSD access" turned on in Settings → Accessibility? */
        fun isEnabled(context: Context): Boolean {
            if (current != null) return true
            val mine = ComponentName(context, UssdAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { it.equals(mine, ignoreCase = true) }
        }
    }
}
