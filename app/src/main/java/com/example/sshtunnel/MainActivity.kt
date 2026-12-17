package com.example.sshtunnel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.sshtunnel.ads.AdManager
import com.example.sshtunnel.ads.BannerAdView
import com.example.sshtunnel.network.ConfigCodec
import com.example.sshtunnel.network.ExportableProfile
import com.example.sshtunnel.network.TunnelConfig
import com.example.sshtunnel.network.TunnelMode
import com.example.sshtunnel.service.TunnelVpnService

class MainActivity : ComponentActivity() {

    private var pendingStartConfig: TunnelConfig? = null

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                pendingStartConfig?.let { launchVpnService(it) }
            } else {
                TunnelVpnService.appendLog("VPN permission denied by user")
            }
            pendingStartConfig = null
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AdManager.initialize(this)
        requestNotificationsIfNeeded()

        setContent {
            MaterialTheme {
                MainScreen(
                    onRequestConnect = { cfg -> beginConnect(cfg) },
                    onRequestDisconnect = { beginDisconnect() }
                )
            }
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun beginConnect(config: TunnelConfig) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingStartConfig = config
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            launchVpnService(config)
        }
    }

    private fun launchVpnService(config: TunnelConfig) {
        val intent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_START
            putExtra(TunnelVpnService.EXTRA_HOST, config.sshHost)
            putExtra(TunnelVpnService.EXTRA_PORT, config.sshPort)
            putExtra(TunnelVpnService.EXTRA_USER, config.sshUser)
            putExtra(TunnelVpnService.EXTRA_PASS, config.sshPassword)
            putExtra(TunnelVpnService.EXTRA_MODE, config.tunnelMode.ordinal)
            putExtra(TunnelVpnService.EXTRA_PROXY, config.remoteProxy)
            putExtra(TunnelVpnService.EXTRA_SNI, config.sniHost)
            putExtra(TunnelVpnService.EXTRA_PAYLOAD, config.payload)
            putExtra(TunnelVpnService.EXTRA_DNS1, config.primaryDns)
            putExtra(TunnelVpnService.EXTRA_DNS2, config.secondaryDns)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun beginDisconnect() {
        val stopIntent = Intent(this, TunnelVpnService::class.java).apply {
            action = TunnelVpnService.ACTION_STOP
        }
        startService(stopIntent)
        AdManager.showInterstitialOnDisconnect(this)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    onRequestConnect: (TunnelConfig) -> Unit,
    onRequestDisconnect: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var isConnected by remember { mutableStateOf(false) }

    var sshHost by remember { mutableStateOf("") }
    var sshPortText by remember { mutableStateOf("22") }
    var sshUser by remember { mutableStateOf("") }
    var sshPassword by remember { mutableStateOf("") }
    var tunnelMode by remember { mutableStateOf(TunnelMode.DIRECT_SSH) }
    var remoteProxy by remember { mutableStateOf("") }
    var sniHost by remember { mutableStateOf("") }
    var payload by remember {
        mutableStateOf("CONNECT [host_port] [protocol][crlf]Host: [host][crlf][crlf]")
    }
    var primaryDns by remember { mutableStateOf("8.8.8.8") }
    var secondaryDns by remember { mutableStateOf("1.1.1.1") }

    var lockSshSettings by remember { mutableStateOf(false) }
    var lockPayloadAndSni by remember { mutableStateOf(false) }
    var configBlob by remember { mutableStateOf("") }
    var configPassphrase by remember { mutableStateOf("default-key") }
    var showPayloadGenerator by remember { mutableStateOf(false) }
    var showPrivacyDialog by remember { mutableStateOf(false) }

    val logs = remember { mutableStateListOf<String>() }
    DisposableEffect(Unit) {
        val listener: (List<String>) -> Unit = { updated ->
            logs.clear()
            logs.addAll(updated)
        }
        TunnelVpnService.addLogListener(listener)
        onDispose { TunnelVpnService.removeLogListener(listener) }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(context.getString(R.string.app_name)) })
        },
        bottomBar = {
            Column {
                BannerAdView()
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Home, contentDescription = null) },
                        label = { Text("Home") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("SSH") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.List, contentDescription = null) },
                        label = { Text("Logs") }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            when (selectedTab) {
                0 -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = if (isConnected) "Status: Connected" else "Status: Disconnected",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TunnelMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = tunnelMode == mode,
                                    enabled = !lockPayloadAndSni,
                                    onClick = { tunnelMode = mode },
                                    label = { Text(mode.label.substringBefore(" ")) }
                                )
                            }
                        }

                        OutlinedTextField(
                            value = remoteProxy,
                            onValueChange = { remoteProxy = it },
                            enabled = !lockPayloadAndSni,
                            label = { Text("Remote Proxy (host:port)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = sniHost,
                            onValueChange = { sniHost = it },
                            enabled = !lockPayloadAndSni,
                            label = { Text("SNI / Bug Host") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = payload,
                            onValueChange = { payload = it },
                            enabled = !lockPayloadAndSni,
                            label = { Text("HTTP Payload") },
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedButton(
                            onClick = { showPayloadGenerator = true },
                            enabled = !lockPayloadAndSni,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Payload Generator")
                        }

                        Button(
                            onClick = {
                                if (!isConnected) {
                                    val cfg = TunnelConfig(
                                        sshHost = sshHost,
                                        sshPort = sshPortText.toIntOrNull() ?: 22,
                                        sshUser = sshUser,
                                        sshPassword = sshPassword,
                                        tunnelMode = tunnelMode,
                                        remoteProxy = remoteProxy,
                                        sniHost = sniHost,
                                        payload = payload,
                                        primaryDns = primaryDns,
                                        secondaryDns = secondaryDns
                                    )
                                    isConnected = true
                                    onRequestConnect(cfg)
                                } else {
                                    isConnected = false
                                    onRequestDisconnect()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isConnected) "Disconnect" else "Connect")
                        }
                    }
                }

                1 -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = sshHost,
                            onValueChange = { sshHost = it },
                            enabled = !lockSshSettings,
                            label = { Text("SSH Host / IP") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = sshPortText,
                            onValueChange = { sshPortText = it },
                            enabled = !lockSshSettings,
                            label = { Text("SSH Port") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = sshUser,
                            onValueChange = { sshUser = it },
                            enabled = !lockSshSettings,
                            label = { Text("SSH Username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = sshPassword,
                            onValueChange = { sshPassword = it },
                            enabled = !lockSshSettings,
                            label = { Text("SSH Password") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = primaryDns,
                                onValueChange = { primaryDns = it },
                                label = { Text("Primary DNS") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = secondaryDns,
                                onValueChange = { secondaryDns = it },
                                label = { Text("Secondary DNS") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = lockSshSettings,
                                onClick = { lockSshSettings = !lockSshSettings },
                                label = { Text("Lock SSH") }
                            )
                            FilterChip(
                                selected = lockPayloadAndSni,
                                onClick = { lockPayloadAndSni = !lockPayloadAndSni },
                                label = { Text("Lock Payload/SNI") }
                            )
                        }

                        OutlinedTextField(
                            value = configPassphrase,
                            onValueChange = { configPassphrase = it },
                            label = { Text("Config Key") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val current = TunnelConfig(
                                        sshHost = sshHost,
                                        sshPort = sshPortText.toIntOrNull() ?: 22,
                                        sshUser = sshUser,
                                        sshPassword = sshPassword,
                                        tunnelMode = tunnelMode,
                                        remoteProxy = remoteProxy,
                                        sniHost = sniHost,
                                        payload = payload,
                                        primaryDns = primaryDns,
                                        secondaryDns = secondaryDns
                                    )
                                    configBlob = ConfigCodec.exportEncrypted(
                                        ExportableProfile(
                                            config = current,
                                            lockSshSettings = lockSshSettings,
                                            lockPayloadAndSni = lockPayloadAndSni
                                        ),
                                        configPassphrase
                                    )
                                    TunnelVpnService.appendLog("Exported encrypted config")
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Export")
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        val imported = ConfigCodec.importEncrypted(configBlob, configPassphrase)
                                        sshHost = imported.config.sshHost
                                        sshPortText = imported.config.sshPort.toString()
                                        sshUser = imported.config.sshUser
                                        sshPassword = imported.config.sshPassword
                                        tunnelMode = imported.config.tunnelMode
                                        remoteProxy = imported.config.remoteProxy
                                        sniHost = imported.config.sniHost
                                        payload = imported.config.payload
                                        primaryDns = imported.config.primaryDns
                                        secondaryDns = imported.config.secondaryDns
                                        lockSshSettings = imported.lockSshSettings
                                        lockPayloadAndSni = imported.lockPayloadAndSni
                                        TunnelVpnService.appendLog("Imported encrypted config")
                                    }.onFailure { err ->
                                        TunnelVpnService.appendLog("Import error: ${err.message}")
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Import")
                            }
                        }

                        OutlinedTextField(
                            value = configBlob,
                            onValueChange = { configBlob = it },
                            label = { Text("Encrypted Config String") },
                            minLines = 2,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedButton(
                            onClick = { showPrivacyDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Privacy Policy")
                        }
                    }
                }

                2 -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Connection Logs", style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = { TunnelVpnService.clearLogs() }) {
                                Text("Clear")
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(logs) { line ->
                                Text(text = line, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPayloadGenerator) {
        val targetSni = sniHost.ifBlank { "example.com" }
        AlertDialog(
            onDismissRequest = { showPayloadGenerator = false },
            title = { Text("Payload Generator") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        payload = "CONNECT [host_port] [protocol][crlf]Host: $targetSni[crlf]X-Online-Host: $targetSni[crlf][crlf]"
                        showPayloadGenerator = false
                    }) {
                        Text("Normal CONNECT + SNI")
                    }
                    Button(onClick = {
                        payload = "GET http://$targetSni/ HTTP/1.1[crlf]Host: $targetSni[crlf][crlf]CONNECT [host_port] [protocol][crlf][crlf]"
                        showPayloadGenerator = false
                    }) {
                        Text("Front Inject")
                    }
                    Button(onClick = {
                        payload = "CONNECT [host_port] [protocol][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf]Host: $targetSni[crlf][crlf]"
                        showPayloadGenerator = false
                    }) {
                        Text("WebSocket Upgrade")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPayloadGenerator = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (showPrivacyDialog) {
        AlertDialog(
            onDismissRequest = { showPrivacyDialog = false },
            title = { Text("Privacy Policy") },
            text = {
                Text(
                    "TunnelForge SSH stores your SSH and tunneling configuration locally on your device. " +
                        "Google AdMob may collect device identifiers and ad interaction data in accordance with Google policies."
                )
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDialog = false }) {
                    Text("Close")
                }
            }
        )
    }
}
