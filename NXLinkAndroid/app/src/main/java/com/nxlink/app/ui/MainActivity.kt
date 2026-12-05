package com.nxlink.app.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.service.DaemonState
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ControlPanel()
                }
            }
        }
    }
}

@Composable
private fun ControlPanel() {
    val context = LocalContext.current

    val linkState by DaemonState.state.collectAsState()
    val rssi by DaemonState.rssi.collectAsState()
    val peer by DaemonState.peerName.collectAsState()
    val lastSync by DaemonState.lastSync.collectAsState()
    val backend by DaemonState.backend.collectAsState()
    val logs by DaemonState.logs.collectAsState()

    var keyText by remember { mutableStateOf(NXLinkPrefs.masterKeyB64(context) ?: "") }
    var hint by remember { mutableStateOf<String?>(null) }
    var bluetoothOn by remember { mutableStateOf(false) }

    val requiredPermissions = remember {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val missing = result.filterValues { !it }.keys
        hint = if (missing.isEmpty()) {
            "权限已授予"
        } else {
            "仍缺少权限：${missing.joinToString()}"
        }
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { }

    LaunchedEffect(Unit) {
        if (requiredPermissions.any {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
        ) {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    LaunchedEffect(Unit) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        while (true) {
            bluetoothOn = manager?.adapter?.isEnabled == true
            delay(1000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "NXLink",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "努比亚 NX721J × macOS 近场剪贴板",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("当前状态", fontWeight = FontWeight.SemiBold)
                InfoRow("链路", linkState.label)
                InfoRow("RSSI", rssi?.let { "$it dBm" } ?: "—")
                InfoRow("对端", peer ?: "—")
                InfoRow("后端", backend)
                InfoRow("最近同步", lastSync ?: "—")
                InfoRow("蓝牙", if (bluetoothOn) "已开启" else "已关闭")
            }
        }

        if (!bluetoothOn) {
            Button(
                onClick = {
                    runCatching {
                        enableBluetoothLauncher.launch(
                            Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                        )
                    }.onFailure { hint = "无法打开蓝牙：${it.message}" }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("打开蓝牙")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("配对密钥", fontWeight = FontWeight.SemiBold)
                Text(
                    "把 Mac 菜单栏「复制 MasterKey（Base64）」的内容粘贴到这里",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { keyText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("MasterKey (Base64)") },
                    singleLine = false,
                    maxLines = 3
                )
                hint?.let {
                    Text(
                        text = it,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val trimmed = keyText.trim()
                            if (!CryptoEngine.isMasterKeyValid(trimmed)) {
                                hint = "无效密钥：应为 32 字节的 Base64（44 字符）"
                            } else {
                                NXLinkPrefs.saveMasterKey(context, trimmed)
                                keyText = trimmed
                                hint = "已保存"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("保存")
                    }

                    Button(
                        onClick = {
                            val trimmed = keyText.trim()
                            if (!CryptoEngine.isMasterKeyValid(trimmed)) {
                                hint = "先填入有效密钥"
                                return@Button
                            }
                            if (requiredPermissions.any {
                                    context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
                                }
                            ) {
                                permissionLauncher.launch(requiredPermissions)
                                return@Button
                            }
                            NXLinkPrefs.saveMasterKey(context, trimmed)
                            runCatching { NXLinkDaemonService.start(context) }
                                .onSuccess { hint = "服务已启动" }
                                .onFailure { hint = "启动失败：${it.message}" }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !NXLinkDaemonService.isRunning
                    ) {
                        Text("启动服务")
                    }
                }

                OutlinedButton(
                    onClick = {
                        NXLinkDaemonService.stop(context)
                        hint = "服务已停止"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = NXLinkDaemonService.isRunning
                ) {
                    Text("停止服务")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("运行日志", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                if (logs.isEmpty()) {
                    Text("暂无日志", fontSize = 12.sp)
                } else {
                    logs.takeLast(14).forEach { line ->
                        Text(
                            text = line,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        Text(
            text = "提示：Android 14/15 限制后台应用读取剪贴板，T2 仅在 App 前台时同步；后台同步由 T3 的 Shizuku/LSPosed 后端接管。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
