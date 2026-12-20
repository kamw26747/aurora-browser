package com.aurora.console

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.aurora.console.control.ControlClient
import com.aurora.console.data.ProfileStore
import com.aurora.console.ui.AuroraApp

/**
 * 只做宿主:建依赖、开 edge-to-edge、把整棵树交给 AuroraApp。
 * 页面与导航在 ui/(见 docs/05 §6)。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = ProfileStore(this)
        val control = ControlClient(this)
        setContent { AuroraApp(store, control) }
    }
}
