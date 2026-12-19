package com.antigravity.samsung

import android.app.Application
import com.antigravity.samsung.runtime.AgyRuntimeManager

class AntigravityApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AgyRuntimeManager.init(this)
    }
}
