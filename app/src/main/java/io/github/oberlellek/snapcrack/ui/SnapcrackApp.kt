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
import androidx.compose.runtime.mutableStateListOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.Prefs
import io.github.oberlellek.snapcrack.camera.SnapCamera
import io.github.oberlellek.snapcrack.media.Capture
import io.github.oberlellek.snapcrack.media.CaptureFiles
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Push

/** Where the user is. The app keeps a simple back stack of these. */
sealed interface Screen {
    data object Camera : Screen
    data class Review(val capture: Capture) : Screen
    data class SendTo(val capture: Capture, val seconds: Int?, val loop: Boolean) : Screen
    data object Chats : Screen
    data class Chat(val peerId: String) : Screen
    /** New snaps of [peerId], or only [replayId] if set (one-time replay). */
    data class Viewer(val peerId: String, val replayId: String? = null) : Screen
    data object Friends : Screen
    data object Settings : Screen
    data class Onboarding(val next: Screen) : Screen
}

private val Screen.needsAccount: Boolean
    get() = this is Screen.SendTo || this is Screen.Chats || this is Screen.Chat || this is Screen.Friends ||
        this is Screen.Settings || this is Screen.Viewer

@Composable
fun SnapcrackApp(
    camera: SnapCamera,
    prefs: Prefs,
    messenger: Messenger,
    crashReport: String?,
    openChatsRequest: Int,
) {
    val context = LocalContext.current
    var crash by remember { mutableStateOf(crashReport) }
    var hasCamera by remember { mutableStateOf(context.granted(Manifest.permission.CAMERA)) }
    var askedOnce by remember { mutableStateOf(false) }
    val stack = remember { mutableStateListOf<Screen>(Screen.Camera) }
    val account by messenger.account.collectAsStateWithLifecycle()
    val requests by messenger.requests.collectAsStateWithLifecycle()
    val unread by rememberQuery(messenger) { messenger.db.unreadCount() }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        askedOnce = true
        hasCamera = result[Manifest.permission.CAMERA] == true || context.granted(Manifest.permission.CAMERA)
    }
    val requestPermissions = {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    fun go(screen: Screen) {
        stack.add(if (screen.needsAccount && account == null) Screen.Onboarding(screen) else screen)
    }

    fun back() {
        val top = stack.removeAt(stack.lastIndex)
        if (top is Screen.Review) top.capture.file.delete()
        if (stack.isEmpty()) stack.add(Screen.Camera)
    }

    fun reset(vararg screens: Screen) {
        stack.clear()
        stack.add(Screen.Camera)
        screens.forEach { go(it) }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasCamera = context.granted(Manifest.permission.CAMERA)
    }
    LaunchedEffect(Unit) {
        CaptureFiles.clear(context)
        if (!hasCamera) requestPermissions()
    }
    LaunchedEffect(openChatsRequest) {
        if (openChatsRequest > 0) reset(Screen.Chats)
    }
    // UnifiedPush asks apps to re-register on every start.
    LaunchedEffect(account?.userId) {
        val activity = context.findActivity() ?: return@LaunchedEffect
        if (account == null) return@LaunchedEffect
        val status = Push.status(activity)
        if (status == Push.STATUS_ACTIVE || (status == Push.STATUS_NO_DISTRIBUTOR && Push.distributors(activity).isNotEmpty())) {
            Push.setUp(activity)
        }
    }

    BackHandler(enabled = stack.size > 1) { back() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (val top = stack.last()) {
            Screen.Camera -> if (!hasCamera) {
                PermissionScreen(askedOnce = askedOnce, onRequest = requestPermissions)
            } else {
                CameraScreen(
                    camera = camera,
                    prefs = prefs,
                    onCaptured = { go(Screen.Review(it)) },
                    unreadCount = (unread ?: 0) + (requests?.incoming?.size ?: 0),
                    onOpenChats = { go(Screen.Chats) },
                )
            }
            is Screen.Review -> ReviewScreen(
                capture = top.capture,
                onClose = { back() },
                onSend = { seconds, loop -> go(Screen.SendTo(top.capture, seconds, loop)) },
            )
            is Screen.SendTo -> SendToScreen(
                messenger = messenger,
                onBack = { stack.removeAt(stack.lastIndex) },
                onOpenFriends = { go(Screen.Friends) },
                onSend = { recipients ->
                    messenger.sendSnap(top.capture.file, top.capture is Capture.Video, top.seconds, top.loop, recipients)
                    reset(Screen.Chats)
                },
            )
            Screen.Chats -> ChatsScreen(
                messenger = messenger,
                onBack = { back() },
                onOpenChat = { go(Screen.Chat(it)) },
                onOpenSnaps = { go(Screen.Viewer(it)) },
                onOpenFriends = { go(Screen.Friends) },
                onOpenSettings = { go(Screen.Settings) },
            )
            is Screen.Chat -> ChatScreen(
                messenger = messenger,
                peerId = top.peerId,
                onBack = { back() },
                onOpenSnaps = { go(Screen.Viewer(top.peerId)) },
                onReplay = { go(Screen.Viewer(top.peerId, replayId = it)) },
            )
            is Screen.Viewer -> SnapViewer(messenger = messenger, peerId = top.peerId, replayId = top.replayId, onClose = { back() })
            Screen.Friends -> FriendsScreen(messenger = messenger, onBack = { back() })
            Screen.Settings -> SettingsScreen(
                messenger = messenger,
                onBack = { back() },
                onAccountDeleted = { reset() },
            )
            is Screen.Onboarding -> OnboardingScreen(
                messenger = messenger,
                onBack = { back() },
                onDone = {
                    stack.removeAt(stack.lastIndex)
                    stack.add(top.next)
                },
            )
        }
    }

    // Version-specific dialogs (e.g. confirming a new device in the Matrix version).
    FlavorOverlay(messenger)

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
