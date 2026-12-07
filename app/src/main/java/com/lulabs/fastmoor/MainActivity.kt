package com.lulabs.fastmoor

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import com.lulabs.fastmoor.engine.Engine
import com.lulabs.fastmoor.ui.AppUi

/** Single activity; all screens are programmatic pages managed by [AppUi]. */
class MainActivity : Activity() {
    private var app: AppUi? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 0.2.1: Theme.DeviceDefault.DayNight adds a system ActionBar ("Fastmoor") above every page's own header; drop it.
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        Engine.init(applicationContext)
        val ui = AppUi(this)
        app = ui
        setContentView(ui.root)
        ui.start(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        app?.handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        app?.onResume()
        // Back from a Settings grant (notification/usage access, permissions): re-arm the Phase-2 listeners.
        com.lulabs.fastmoor.core.Bg.io.execute { try { com.lulabs.fastmoor.engine.TriggerHub.refresh(applicationContext) } catch (_: Exception) {} }
    }

    override fun onPause() {
        app?.onPause()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (app?.back() == true) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        app?.onConfig(newConfig)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        app?.onPermissionResult(requestCode)
    }

    override fun onDestroy() {
        app?.destroy()
        app = null
        super.onDestroy()
    }
}
