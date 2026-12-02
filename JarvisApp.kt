package com.erictech.jarvis.android

import android.app.Application
import com.erictech.jarvis.android.core.Prefs

class JarvisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }
}
