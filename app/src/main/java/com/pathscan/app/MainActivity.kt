package com.pathscan.app

import android.Manifest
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
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                AppRoot(controller, keepScreenOn = { on ->
                    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                })
            }
        }
    }
}

private enum class Tab(val title: String, val icon: ImageVector) {
    CONNECT("Connect", Icons.Filled.Home),
    ENGINE("Engine", Icons.Filled.Build),
    MODULES("Modules", Icons.Filled.Search),
    LIVE("Live", Icons.Filled.PlayArrow),
    LOG("Log", Icons.AutoMirrored.Filled.List),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(controller: ScannerController, keepScreenOn: (Boolean) -> Unit) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(Tab.CONNECT) }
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

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text("PathScan")
                            Text(statusLine(connection), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    actions = {
                        if (busy != null) {
                            IconButton(onClick = { controller.cancel() }) {
                                Icon(Icons.Filled.Close, contentDescription = "Cancel")
                            }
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
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(t.icon, contentDescription = t.title) },
                        label = { Text(t.title) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val modifier = Modifier.padding(padding).fillMaxSize()
        when (tab) {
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
                bondedDevices = {
                    if (!hasBluetoothPermission(context)) emptyList()
                    else try {
                        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.toList().orEmpty()
                    } catch (e: SecurityException) {
                        emptyList()
                    }
                },
                modifier = modifier,
            )
            Tab.ENGINE -> EngineScreen(controller, connection, modifier)
            Tab.MODULES -> ModulesScreen(controller, connection, modifier)
            Tab.LIVE -> LiveScreen(controller, connection, modifier)
            Tab.LOG -> LogScreen(controller, connection, modifier)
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
