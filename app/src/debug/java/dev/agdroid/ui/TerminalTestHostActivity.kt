package dev.agdroid.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge

/** Debug-only Compose host mirroring MainActivity's edge-to-edge, adjustResize, and configChanges for device tests. */
class TerminalTestHostActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
    }
}
