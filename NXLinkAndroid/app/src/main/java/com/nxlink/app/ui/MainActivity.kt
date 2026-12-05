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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxlink.app.R
import com.nxlink.app.ble.BleProximityClient.LinkState
import com.nxlink.app.clipboard.ShizukuBridge
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.service.DaemonState
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val BrandBlue = Color(0xFF0B2C86)
private val PageBackground = Color(0xFFF4F6FB)
private val InkPrimary = Color(0xFF161D2B)
private val InkSecondary = Color(0xFF6E7789)
private val OkGreen = Color(0xFF1FA463)
private val WarnOrange = Color(0xFFB87400)
private val CardWhite = Color.White
private val SoftButton = Color(0xFFE8ECF4)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = BrandBlue,
                    background = PageBackground,
                    surface = CardWhite
                )
            ) {
                HomeScreen()
            }
        }
    }
}

@Composable
private fun HomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val state by DaemonState.state.collectAsState()
    val recent by DaemonState.recent.collectAsState()

    var bluetoothOn by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val permissions = remember {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }
    val bluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { }

    val missingPermission = permissions.any {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    val hasCode = CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: "")

    LaunchedEffect(Unit) {
        if (missingPermission) permissionLauncher.launch(permissions)
    }
    LaunchedEffect(Unit) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        while (true) {
            bluetoothOn = manager?.adapter?.isEnabled == true
            delay(1000)
        }
    }
    LaunchedEffect(hasCode) {
        if (!hasCode) showSettings = true
    }
    LaunchedEffect(Unit) {
        if (ShizukuBridge.isRunning() && !ShizukuBridge.isAuthorized()) {
            delay(800)
            ShizukuBridge.requestPermission()
        }
    }
    LaunchedEffect(message) {
        if (message != null) {
            delay(2000)
            message = null
        }
    }

    val primaryLabel = when {
        missingPermission -> "去允许"
        !bluetoothOn -> "打开蓝牙"
        !hasCode -> "填写配对码"
        NXLinkDaemonService.isRunning -> "暂停同步"
        else -> "开启同步"
    }
    val caption = when {
        missingPermission -> "还差一步：允许蓝牙和通知"
        !bluetoothOn -> "还差一步：把蓝牙打开"
        !hasCode -> "还差一步：填电脑上的配对码"
        state == LinkState.ACTIVE -> "两边复制的内容会自动同步"
        else -> state.hint
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Image(
                painter = painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
            )
            Spacer(Modifier.width(10.dp))
            Text("NXLink", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { showSettings = true }) {
                Text("设置", fontSize = 13.sp, color = InkSecondary)
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = CardWhite)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusColor(state))
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.label,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = InkPrimary
                    )
                }
                Text(caption, fontSize = 13.sp, color = InkSecondary)

                if (recent.isNotEmpty()) {
                    HorizontalDivider(color = Color(0xFFEFF1F6))
                    recent.take(3).forEach { clip ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = clip.direction,
                                fontSize = 12.sp,
                                color = InkSecondary,
                                modifier = Modifier.width(64.dp)
                            )
                            Text(
                                text = clip.preview,
                                fontSize = 13.sp,
                                color = InkPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(clip.time, fontSize = 12.sp, color = InkSecondary)
                        }
                    }
                }
            }
        }

        Button(
            onClick = {
                when {
                    missingPermission -> permissionLauncher.launch(permissions)
                    !bluetoothOn -> runCatching {
                        bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    }
                    !hasCode -> showSettings = true
                    NXLinkDaemonService.isRunning -> {
                        NXLinkDaemonService.stop(context)
                        message = "已暂停"
                    }
                    else -> {
                        NXLinkDaemonService.start(context)
                        message = "正在连接"
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (NXLinkDaemonService.isRunning) SoftButton else BrandBlue,
                contentColor = if (NXLinkDaemonService.isRunning) InkPrimary else Color.White
            )
        ) {
            Text(primaryLabel, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }

        message?.let {
            Text(it, fontSize = 12.sp, color = OkGreen, modifier = Modifier.padding(start = 4.dp))
        }
    }

    if (showSettings) {
        SettingsDialog(
            onDismiss = { showSettings = false },
            onReconnect = {
                NXLinkDaemonService.stop(context)
                scope.launch {
                    delay(300)
                    NXLinkDaemonService.start(context)
                }
                showSettings = false
                message = "正在重连"
            }
        )
    }
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit, onReconnect: () -> Unit) {
    val context = LocalContext.current
    var code by remember { mutableStateOf(NXLinkPrefs.masterKeyB64(context) ?: "") }
    var feedback by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("配对码", fontSize = 13.sp, color = InkSecondary)
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp)
                )
                Text(
                    "在电脑的 Lainux 菜单里点「复制配对码」，粘贴到这里，只需一次。",
                    fontSize = 12.sp,
                    color = InkSecondary
                )
                feedback?.let { Text(it, fontSize = 12.sp, color = WarnOrange) }
                TextButton(
                    onClick = {
                        if (NXLinkDaemonService.isRunning) {
                            NXLinkDaemonService.stop(context)
                        }
                        code = ""
                        feedback = "已清空，请重新粘贴"
                    }
                ) { Text("清空配对码", fontSize = 12.sp) }
                Text(
                    "重新连接",
                    fontSize = 13.sp,
                    color = BrandBlue,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = code.trim()
                    if (!CryptoEngine.isMasterKeyValid(trimmed)) {
                        feedback = "这串配对码不完整"
                    } else {
                        NXLinkPrefs.saveMasterKey(context, trimmed)
                        onDismiss()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

private fun statusColor(state: LinkState): Color = when (state) {
    LinkState.ACTIVE -> OkGreen
    LinkState.SCANNING, LinkState.CONNECTING, LinkState.HANDSHAKING -> Color(0xFFE0A000)
    LinkState.ERROR -> WarnOrange
    else -> Color(0xFFB9C0CE)
}
