package io.github.oberlellek.snapcrack.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.oberlellek.snapcrack.Prefs
import io.github.oberlellek.snapcrack.camera.SnapCamera
import io.github.oberlellek.snapcrack.media.Capture
import io.github.oberlellek.snapcrack.media.CaptureFiles

@Composable
fun SnapcrackApp(camera: SnapCamera, prefs: Prefs, crashReport: String?) {
    val context = LocalContext.current
    var crash by remember { mutableStateOf(crashReport) }
    var hasCamera by remember { mutableStateOf(context.granted(Manifest.permission.CAMERA)) }
    var askedOnce by remember { mutableStateOf(false) }
    var capture by remember { mutableStateOf<Capture?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        askedOnce = true
        hasCamera = result[Manifest.permission.CAMERA] == true || context.granted(Manifest.permission.CAMERA)
    }
    val requestPermissions = {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasCamera = context.granted(Manifest.permission.CAMERA)
    }
    LaunchedEffect(Unit) {
        CaptureFiles.clear(context)
        if (!hasCamera) requestPermissions()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val current = capture
        when {
            !hasCamera -> PermissionScreen(askedOnce = askedOnce, onRequest = requestPermissions)
            current != null -> {
                BackHandler { current.file.delete(); capture = null }
                ReviewScreen(
                    capture = current,
                    onClose = { current.file.delete(); capture = null },
                )
            }
            else -> CameraScreen(camera = camera, prefs = prefs, onCaptured = { capture = it }, unreadCount = 0, pendingFriendRequests = 0, onOpenChats = {}, onOpenFriends = {})
        }
    }

    crash?.let { report ->
        CrashDialog(report = report, onDismiss = { crash = null })
    }
}

private fun Context.granted(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

@Composable
private fun PermissionScreen(askedOnce: Boolean, onRequest: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Snapcrack braucht die Kamera", style = MaterialTheme.typography.headlineSmall, color = Color.White)
        Spacer(Modifier.height(12.dp))
        Text(
            "Für Videos mit Ton auch das Mikrofon. Alles bleibt auf deinem Handy, " +
                "bis du selbst etwas speicherst.",
            color = Color.White.copy(alpha = 0.75f),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequest) { Text("Zugriff erlauben") }
        if (askedOnce) {
            TextButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }) { Text("In den Einstellungen erlauben") }
        }
    }
}

@Composable
private fun CrashDialog(report: String, onDismiss: () -> Unit) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Snapcrack ist abgestürzt") },
        text = {
            Column {
                Text("Kopier den Bericht und schick ihn weiter, dann kann der Fehler behoben werden.")
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        report,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(report)); onDismiss() }) { Text("Kopieren") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Schließen") } },
    )
}
