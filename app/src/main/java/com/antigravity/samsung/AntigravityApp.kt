package com.antigravity.samsung

import android.app.Application
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.CrashGuard

class AntigravityApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.onAppStart(this)
        AgyRuntimeManager.init(this)
    }
}
