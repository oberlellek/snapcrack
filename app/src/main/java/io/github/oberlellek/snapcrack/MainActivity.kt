package io.github.oberlellek.snapcrack

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.pm.PackageInfoCompat
import io.github.oberlellek.snapcrack.camera.SnapCamera
import io.github.oberlellek.snapcrack.messaging.Notifier
import io.github.oberlellek.snapcrack.ui.SnapcrackApp as SnapcrackUi
import io.github.oberlellek.snapcrack.ui.theme.SnapcrackTheme

class MainActivity : ComponentActivity() {
    private lateinit var camera: SnapCamera
    private val openChatsRequest = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Drawn edge to edge (the camera image reaches behind the bars), but status bar and
        // gesture navigation stay visible and usable. Light icons: the app is always dark.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        packageManager.getPackageInfo(packageName, 0).let {
            BuildConfigInfo.versionName = it.versionName ?: "?"
            BuildConfigInfo.versionCode = PackageInfoCompat.getLongVersionCode(it)
        }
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

    override fun onDestroy() {
        camera.release()
        super.onDestroy()
    }
}
