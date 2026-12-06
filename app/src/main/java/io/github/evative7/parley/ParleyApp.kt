package io.github.evative7.parley

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import io.github.evative7.parley.debug.AppLog

@HiltAndroidApp
class ParleyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
    }
}
