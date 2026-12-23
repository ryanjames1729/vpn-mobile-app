package dev.homeshield.app

import android.app.Application
import dev.homeshield.app.work.HeartbeatWorker

class HomeshieldApp : Application() {
    override fun onCreate() {
        super.onCreate()
        HeartbeatWorker.schedule(this)
    }
}
