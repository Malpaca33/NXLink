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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxlink.app.R
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.service.DaemonState
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BrandBlue = Color(0xFF1442BF)
private val BrandYellow = Color(0xFFF5B700)
private val PageBackground = Color(0xFFF5F7FB)
private val InkPrimary = Color(0xFF1A2233)
private val InkSecondary = Color(0xFF6B7488)
private val OkGreen = Color(0xFF1FA463)
private val WarnOrange = Color(0xFFE08800)
private val SoftCard = Color(0xFFFFFFFF)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = BrandBlue,
                    secondary = BrandYellow,
                    background = PageBackground,
                    surface = SoftCard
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
    val clipboard = LocalClipboardManager.current

    val state by DaemonState.state.collectAsState()
    val lastSync by DaemonState.lastSync.collectAsState()
    val lastPreview by DaemonState.lastPreview.collectAsState()
    val lastDirection by DaemonState.lastDirection.collectAsState()
    val logs by DaemonState.logs.collectAsState()

    var bluetoothOn by remember { mutableStateOf(false) }
    var showPairing by remember { mutableStateOf(false) }
    var temporaryMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val requiredPermissions = remember {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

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

    val missingPermission = requiredPermissions.any {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    val hasCode = CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: "")

    // 面板只给一句"现在该做什么"，不暴露任何技术名词
    val actionHint: String? = when {
        missingPermission -> "需要你允许蓝牙和通知，应用才能工作"
        !bluetoothOn -> "蓝牙关着，打开它才能连上电脑"
        !hasCode -> "还差一步：把电脑上的配对码填进来"
        state == com.nxlink.app.ble.BleProximityClient.LinkState.IDLE -> "点下面的按钮，开始和电脑同步"
        state == com.nxlink.app.ble.BleProximityClient.LinkState.STANDBY -> "把手机拿近电脑一点，会自动连上"
        state == com.nxlink.app.ble.BleProximityClient.LinkState.ERROR -> "先看看蓝牙开没开，再点下面的按钮重试"
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 品牌头图
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
            )
            Spacer(Modifier.size(12.dp))
            Column {
                Text(
                    text = "NXLink",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = InkPrimary
                )
                Text(
                    text = "手机上复制，电脑上粘贴",
                    fontSize = 13.sp,
                    color = InkSecondary
                )
            }
        }

        // 状态大卡
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = SoftCard)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusColor(state))
                    )
                    Spacer(Modifier.size(10.dp))
                    Text(
                        text = state.label,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = InkPrimary
                    )
                }
                Text(
                    text = if (state == com.nxlink.app.ble.BleProximityClient.LinkState.ACTIVE) {
                        "手机和电脑已经连上，两边复制都能自动同步"
                    } else {
                        state.hint
                    },
                    fontSize = 14.sp,
                    color = InkSecondary
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        lastPreview == null -> "还没有同步过内容"
                        lastDirection == null -> "上次同步：${lastSync ?: "刚刚"}"
                        else -> "上次同步：$lastDirection · $lastPreview"
                    },
                    fontSize = 13.sp,
                    color = InkSecondary
                )
            }
        }

        // 行动提示卡：只在需要用户做事时出现
        if (actionHint != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF7E0))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "现在需要你做一件事",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = InkPrimary
                    )
                    Text(text = actionHint, fontSize = 14.sp, color = InkPrimary)
                    Button(
                        onClick = {
                            when {
                                missingPermission -> permissionLauncher.launch(requiredPermissions)
                                !bluetoothOn -> runCatching {
                                    enableBluetoothLauncher.launch(
                                        Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                                    )
                                }
                                !hasCode -> showPairing = true
                                else -> {
                                    NXLinkDaemonService.start(context)
                                    temporaryMessage = "正在连接，稍等几秒"
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = BrandBlue),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = when {
                                missingPermission -> "去允许"
                                !bluetoothOn -> "打开蓝牙"
                                !hasCode -> "填写配对码"
                                else -> "开始连接"
                            }
                        )
                    }
                }
            }
        }

        // 主开关（有行动提示且未运行时，不重复出现第二个按钮）
        if (actionHint == null || NXLinkDaemonService.isRunning) {
        Button(
            onClick = {
                if (NXLinkDaemonService.isRunning) {
                    NXLinkDaemonService.stop(context)
                    temporaryMessage = "同步已暂停"
                } else if (!hasCode) {
                    showPairing = true
                } else {
                    NXLinkDaemonService.start(context)
                    temporaryMessage = "正在连接，稍等几秒"
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (NXLinkDaemonService.isRunning) Color(0xFFE9EDF5) else BrandBlue,
                contentColor = if (NXLinkDaemonService.isRunning) InkPrimary else Color.White
            )
        ) {
            Text(
                text = if (NXLinkDaemonService.isRunning) "暂停同步" else "开启同步",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        }

        // 使用说明（人话）
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = SoftCard)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("怎么用", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = InkPrimary)
                Text("1. 打开这个页面，让手机和电脑靠近", fontSize = 13.sp, color = InkSecondary)
                Text("2. 在任意应用里复制文字，电脑上直接粘贴", fontSize = 13.sp, color = InkSecondary)
                Text("3. 电脑上复制，回到手机粘贴即可", fontSize = 13.sp, color = InkSecondary)
                Text(
                    "手机锁屏或切到别的应用时，同步会暂停——这是系统的规定，不是坏了。",
                    fontSize = 12.sp,
                    color = WarnOrange
                )
            }
        }

        // 更多设置（默认收起，避免术语干扰）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = { showPairing = true },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(if (hasCode) "配对码" else "填配对码")
            }
            OutlinedButton(
                onClick = {
                    NXLinkDaemonService.stop(context)
                    temporaryMessage = "正在重新连接…"
                    scope.launch {
                        delay(350)
                        NXLinkDaemonService.start(context)
                    }
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp),
                enabled = NXLinkDaemonService.isRunning
            ) {
                Text("重连")
            }
        }

        temporaryMessage?.let {
            Text(
                text = it,
                fontSize = 12.sp,
                color = OkGreen,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        Text(
            text = "不经过网络 · 只在你的两台设备之间传输",
            fontSize = 11.sp,
            color = InkSecondary,
            modifier = Modifier.padding(bottom = 8.dp)
        )
    }

    if (showPairing) {
        PairingDialog(
            context = context,
            hasCode = hasCode,
            clipboard = clipboard,
            onDismiss = { showPairing = false },
            onSaved = {
                showPairing = false
                temporaryMessage = "配对码已保存"
            }
        )
    }
}

@Composable
private fun PairingDialog(
    context: android.content.Context,
    hasCode: Boolean,
    clipboard: androidx.compose.ui.platform.ClipboardManager,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    var code by remember {
        mutableStateOf(NXLinkPrefs.masterKeyB64(context) ?: "")
    }
    var feedback by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (hasCode) "配对码" else "填一下配对码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "在电脑上打开 Lainux 的菜单，点「复制配对码」，再粘贴到这里。只需要做一次。",
                    fontSize = 13.sp,
                    color = InkSecondary
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("配对码") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp)
                )
                feedback?.let {
                    Text(it, fontSize = 12.sp, color = if (it.contains("已保存")) OkGreen else WarnOrange)
                }
                TextButton(
                    onClick = {
                        val pasted = clipboard.getText()?.text?.trim().orEmpty()
                        if (pasted.isNotEmpty()) {
                            code = pasted
                            feedback = "已从剪贴板粘贴"
                        } else {
                            feedback = "剪贴板里没有内容"
                        }
                    }
                ) {
                    Text("从剪贴板粘贴")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = code.trim()
                    if (!CryptoEngine.isMasterKeyValid(trimmed)) {
                        feedback = "这串配对码不完整，请重新复制"
                    } else {
                        NXLinkPrefs.saveMasterKey(context, trimmed)
                        onSaved()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun statusColor(state: com.nxlink.app.ble.BleProximityClient.LinkState): Color =
    when (state) {
        com.nxlink.app.ble.BleProximityClient.LinkState.ACTIVE -> OkGreen
        com.nxlink.app.ble.BleProximityClient.LinkState.SCANNING,
        com.nxlink.app.ble.BleProximityClient.LinkState.CONNECTING,
        com.nxlink.app.ble.BleProximityClient.LinkState.HANDSHAKING -> BrandYellow
        com.nxlink.app.ble.BleProximityClient.LinkState.ERROR -> WarnOrange
        else -> Color(0xFFB9C0CE)
    }
