package software.toolshub.telecomserverapp.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import software.toolshub.telecomserverapp.TelecomApp

/** The shop phone restarted (or the app was updated): connect again without opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (TelecomApp.of(context).store.signedIn) AgentService.start(context)
            }
        }
    }
}
