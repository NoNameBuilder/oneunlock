package dev.oneunlock.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import dev.oneunlock.app.system.CrashReporter

class OneUnlockApp : Application() {
    override fun onCreate() {
        CrashReporter.install(this)
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }
}
