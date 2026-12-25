package dev.homeshield.app

import android.app.Application
import dev.homeshield.app.data.ServerStore
import dev.homeshield.app.notify.Notifications
import dev.homeshield.app.work.AuditWorker
import dev.homeshield.app.work.CheckInWorker
import dev.homeshield.app.work.HeartbeatWorker

class HomeshieldApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        HeartbeatWorker.schedule(this)
        AuditWorker.schedule(this)
        // Keeps the check-in schedule alive across app updates and restarts.
        val store = ServerStore(this)
        if (store.isEnrolled()) CheckInWorker.schedule(this, store.history().intervalSeconds, replace = false)
    }
}
