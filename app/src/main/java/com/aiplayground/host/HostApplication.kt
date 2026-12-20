package com.aiplayground.host

import android.app.Application
import com.aiplayground.host.runtime.HostRuntime

class HostApplication : Application() {
    lateinit var runtime: HostRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = HostRuntime(this)
    }
}
