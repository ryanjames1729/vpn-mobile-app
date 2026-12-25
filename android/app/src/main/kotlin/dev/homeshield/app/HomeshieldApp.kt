package dev.homeshield.app

import android.app.Application
import dev.homeshield.app.notify.Notifications
import dev.homeshield.app.work.AuditWorker
import dev.homeshield.app.work.HeartbeatWorker

class HomeshieldApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        HeartbeatWorker.schedule(this)
        AuditWorker.schedule(this)
    }
}
