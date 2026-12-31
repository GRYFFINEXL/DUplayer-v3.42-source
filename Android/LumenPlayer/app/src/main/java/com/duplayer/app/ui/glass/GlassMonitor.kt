package com.duplayer.app.ui.glass

import com.duplayer.app.ui.I18n
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat

/** 省电 / 危急低内存自动降档，恢复时自动解除；能力判断集中在 GlassCapabilities */
object GlassMonitor {
    private const val TAG = "GlassMonitor"
    private var installed = false
    private var notified = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(c: android.content.res.Configuration) {}
            override fun onLowMemory() {
                val before = GlassCapabilities.current
                GlassCapabilities.forceTint()
                if (before != GlassTier.TINT) toastOnce(app)
            }
            override fun onTrimMemory(level: Int) {
                val before = GlassCapabilities.current
                GlassCapabilities.onTrim(level)
                val after = GlassCapabilities.current
                if (after == GlassTier.TINT && before != GlassTier.TINT) toastOnce(app)
            }
        })
        try {
            ContextCompat.registerReceiver(
                app,
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val before = GlassCapabilities.current
                        val after = GlassCapabilities.compute(app)
                        if (after == GlassTier.TINT && before != GlassTier.TINT) {
                            toastOnce(app)
                        } else if (after != GlassTier.TINT) {
                            notified = false
                        }
                    }
                },
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (t: Throwable) {
            Log.w(TAG, "registerReceiver(POWER_SAVE_MODE_CHANGED) failed: ${t.message}")
        }
    }

    private fun toastOnce(ctx: Context) {
        if (notified) return
        notified = true
        Toast.makeText(ctx, I18n.l("已切至省电材质"), Toast.LENGTH_SHORT).show()
    }
}

