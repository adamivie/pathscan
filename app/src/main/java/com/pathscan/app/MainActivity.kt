package com.pathscan.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.pathscan.app.dash.DashboardScreen
import com.pathscan.app.ui.AppBackdrop
import com.pathscan.app.ui.LocalAppStyle
import com.pathscan.app.ui.PathScanTheme
import com.pathscan.app.ui.StyleScreen
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private val controller get() = (application as PathScanApp).controller

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importAsBuiltFromIntent(intent)
    }

    /** When launched by opening a `.ab` file, read it and import it. */
    private fun importAsBuiltFromIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val text = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (text == null) {
            controller.toast("Could not read that file")
            return
        }
        val error = controller.importAsBuiltFile(text)
        controller.toast(error ?: "As-built file imported — see Tools › Modules")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        intent?.let { importAsBuiltFromIntent(it) }
        val app = application as PathScanApp
        setContent {
            val style by app.settings.style.collectAsStateWithLifecycle()
            PathScanTheme(style) {
                Box(Modifier.fillMaxSize()) {
                    AppBackdrop(style, Modifier.fillMaxSize())
                    AppRoot(controller, app.settings, keepScreenOn = { on ->
                        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    })
                }
            }
        }
    }
}

private enum class Tab(val title: String, val icon: ImageVector) {
    CONNECT("Connect", Icons.Filled.Home),
    ENGINE("Engine", Icons.Filled.Build),
    MODULES("Tools", Icons.Filled.Search),
    DASH("Dash", Icons.Filled.PlayArrow),
    LOG("Log", Icons.AutoMirrored.Filled.List),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(controller: ScannerController, settings: SettingsStore, keepScreenOn: (Boolean) -> Unit) {
    val context = LocalContext.current
    val style = LocalAppStyle.current
    var tab by rememberSaveable { mutableStateOf(Tab.CONNECT) }
    var showStyle by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showStyle) { showStyle = false }
    val connection by controller.connection.collectAsStateWithLifecycle()
    val busy by controller.busy.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        controller.messages.collect { snackbar.showSnackbar(it) }
    }
    LaunchedEffect(connection) {
        keepScreenOn(connection !is ScannerController.Connection.Disconnected)
    }

    val bluetoothGranted = remember { mutableStateOf(hasBluetoothPermission(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        bluetoothGranted.value = granted
    }
    val bluetoothAdapter = remember { context.getSystemService(BluetoothManager::class.java)?.adapter }
    var bluetoothOn by remember { mutableStateOf(bluetoothAdapter?.isEnabled == true) }
    val enableLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        bluetoothOn = bluetoothAdapter?.isEnabled == true
    }
    val bondedDevices: () -> List<BluetoothDevice> = {
        if (!hasBluetoothPermission(context)) emptyList()
        else try {
            bluetoothAdapter?.bondedDevices?.toList().orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }
    }
    // Reconnect to the remembered adapter once per app start.
    LaunchedEffect(bluetoothGranted.value, bluetoothOn) {
        if (bluetoothGranted.value && bluetoothOn) controller.autoConnect(bondedDevices())
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.35f)),
                    title = {
                        Column {
                            Text(if (showStyle) "Settings" else "PathScan", fontWeight = FontWeight.Bold)
                            Text(
                                if (showStyle) "Look and behavior" else statusLine(connection),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    actions = {
                        if (busy != null) {
                            IconButton(onClick = { controller.cancel() }) {
                                Icon(Icons.Filled.Close, contentDescription = "Cancel")
                            }
                        }
                        IconButton(onClick = { showStyle = !showStyle }) {
                            Icon(
                                if (showStyle) Icons.Filled.Check else Icons.Filled.Settings,
                                contentDescription = if (showStyle) "Done" else "Settings",
                                tint = if (showStyle) style.accent else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    },
                )
                busy?.let { b ->
                    val p = b.progress
                    Text(
                        text = b.label + (p?.let { " — ${it.current} (${it.done}/${it.total}, found ${it.found})" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    if (p != null && p.total > 0) {
                        LinearProgressIndicator(
                            progress = { p.done.toFloat() / p.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color.Black.copy(alpha = 0.55f)) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t && !showStyle,
                        onClick = {
                            tab = t
                            showStyle = false
                        },
                        icon = { Icon(t.icon, contentDescription = t.title) },
                        label = { Text(t.title) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val modifier = Modifier.padding(padding).fillMaxSize()
        val screen: Any = if (showStyle) "style" else tab
        AnimatedContent(
            targetState = screen,
            transitionSpec = {
                if (style.animations) {
                    (fadeIn(tween(220)) + slideInVertically(tween(260)) { it / 24 }) togetherWith fadeOut(tween(160))
                } else {
                    EnterTransition.None togetherWith ExitTransition.None
                }
            },
            label = "screen",
        ) { target ->
            when (target) {
                "style" -> {
                    val current by settings.style.collectAsStateWithLifecycle()
                    val behavior by settings.behavior.collectAsStateWithLifecycle()
                    StyleScreen(
                        current, onChange = settings::updateStyle,
                        behavior = behavior, onBehaviorChange = settings::updateBehavior,
                        modifier = modifier,
                    )
                }
                Tab.CONNECT -> ConnectScreen(
                    controller = controller,
                    connection = connection,
                    permissionGranted = bluetoothGranted.value,
                    requestPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                    },
                    openBluetoothSettings = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                    bondedDevices = bondedDevices,
                    bluetoothOn = bluetoothOn,
                    requestBluetoothOn = {
                        bluetoothOn = bluetoothAdapter?.isEnabled == true
                        if (!bluetoothOn) enableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    },
                    lastAdapter = settings.behavior.collectAsStateWithLifecycle().value,
                    modifier = modifier,
                )
                Tab.ENGINE -> EngineScreen(controller, connection, modifier)
                Tab.MODULES -> ModulesScreen(controller, connection, modifier)
                Tab.DASH -> DashboardScreen(controller, settings, connection, modifier)
                Tab.LOG -> LogScreen(controller, connection, modifier)
            }
        }
    }
}

private fun statusLine(c: ScannerController.Connection): String = when (c) {
    ScannerController.Connection.Disconnected -> "Not connected"
    is ScannerController.Connection.Connecting -> "Connecting to ${c.deviceName}…"
    is ScannerController.Connection.Connected -> when {
        c.protocol != null -> "${c.deviceName} · ${c.protocol.label}"
        else -> "${c.deviceName} · vehicle not detected"
    }
}

fun hasBluetoothPermission(context: android.content.Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
