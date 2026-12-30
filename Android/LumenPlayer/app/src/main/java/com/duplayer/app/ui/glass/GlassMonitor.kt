package com.duplayer.app.ui.glass

import com.duplayer.app.ui.I18n
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.widget.Toast

/** 省电 / 低内存自动降档，仅通知一次；能力判断集中在 GlassCapabilities */
object GlassMonitor {
    private var installed = false
    private var notified = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(c: android.content.res.Configuration) {}
            override fun onLowMemory() {
                GlassCapabilities.trimmed = true
                GlassCapabilities.forceTint()
                toastOnce(app)
            }
            override fun onTrimMemory(level: Int) {
                val before = GlassCapabilities.current
                GlassCapabilities.onTrim(level)
                if (before != GlassCapabilities.current) toastOnce(app)
            }
        })
        try {
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val before = GlassCapabilities.current
                    GlassCapabilities.compute(app)
                    if (before != GlassCapabilities.current) toastOnce(app)
                }
            }, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        } catch (_: Throwable) {}
    }

    private fun toastOnce(ctx: Context) {
        if (notified) return
        notified = true
        Toast.makeText(ctx, I18n.l("已切至省电材质"), Toast.LENGTH_SHORT).show()
    }
}
