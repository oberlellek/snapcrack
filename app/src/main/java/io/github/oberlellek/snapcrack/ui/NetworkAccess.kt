package io.github.oberlellek.snapcrack.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/**
 * GrapheneOS lets users switch off network access per app (permission "Netzwerk"). It is asked
 * for when an app is installed, but if a permission is only added by an update (as it happened
 * with Snapcrack's first versions), it starts out switched off.
 */
object NetworkAccess {
    fun isBlocked(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED

    fun openAppSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/**
 * Shows a banner while network access is switched off. "Erlauben" asks the system first (on
 * GrapheneOS this may show a dialog); if that does not help, it opens the app's settings.
 */
@Composable
fun NetworkAccessBanner() {
    val context = LocalContext.current
    var blocked by remember { mutableStateOf(NetworkAccess.isBlocked(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { blocked = NetworkAccess.isBlocked(context) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        blocked = !granted && NetworkAccess.isBlocked(context)
        if (blocked) NetworkAccess.openAppSettings(context)
    }
    if (blocked) {
        Banner(
            "Snapcrack darf nicht ins Internet. Erlaube unter Berechtigungen „Netzwerk“.",
            actionLabel = "Erlauben",
            onAction = { launcher.launch(Manifest.permission.INTERNET) },
        )
    }
}
