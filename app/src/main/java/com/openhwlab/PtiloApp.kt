package com.openhwlab

import android.app.Application
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ThemeMode

/**
 * Applies the saved day/night choice before any activity inflates, so the first
 * frame is already the right palette (no light/dark flash on launch).
 */
class PtiloApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCtx.init(this)
        ThemeMode.apply(ThemeMode.get(this))
    }
}
