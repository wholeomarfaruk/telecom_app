package software.toolshub.telecomserverapp

import android.app.Application
import android.content.Context
import software.toolshub.telecomserverapp.agent.Notifications
import software.toolshub.telecomserverapp.data.Store
import software.toolshub.telecomserverapp.net.Api

/** One Store (encrypted settings) and one Api for the whole app. */
class TelecomApp : Application() {

    lateinit var store: Store
        private set

    lateinit var api: Api
        private set

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        api = Api(store)
        Notifications.createChannel(this)
    }

    companion object {
        fun of(context: Context): TelecomApp = context.applicationContext as TelecomApp
    }
}
