package io.github.oberlellek.snapcrack

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.oberlellek.snapcrack.camera.SnapCamera
import io.github.oberlellek.snapcrack.messaging.Notifier
import io.github.oberlellek.snapcrack.ui.SnapcrackApp as SnapcrackUi
import io.github.oberlellek.snapcrack.ui.theme.SnapcrackTheme

class MainActivity : ComponentActivity() {
    private lateinit var camera: SnapCamera
    private val openChatsRequest = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        packageManager.getPackageInfo(packageName, 0).let {
            BuildConfigInfo.versionName = it.versionName ?: "?"
            BuildConfigInfo.versionCode = PackageInfoCompat.getLongVersionCode(it)
        }
        hideSystemBars()

        val prefs = Prefs(this)
        camera = SnapCamera(applicationContext).apply {
            setFront(prefs.front)
            setTargetFps(prefs.targetFps)
        }
        val crashReport = CrashLog.consume(this)

        if (intent?.getBooleanExtra(Notifier.EXTRA_OPEN_CHATS, false) == true) openChatsRequest.intValue++

        setContent {
            SnapcrackTheme {
                SnapcrackUi(
                    camera = camera,
                    prefs = prefs,
                    messenger = SnapcrackApp.messenger(this),
                    crashReport = crashReport,
                    openChatsRequest = openChatsRequest.intValue,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(Notifier.EXTRA_OPEN_CHATS, false)) openChatsRequest.intValue++
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        camera.release()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
