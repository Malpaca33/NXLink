package com.nxlink.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import com.nxlink.app.service.ReceivedFileEntry
import com.nxlink.app.service.RecentClip
import com.nxlink.app.transfer.TransferProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ApplePalette(
    val canvas: Color,
    val card: Color,
    val cardSubtle: Color,
    val border: Color,
    val inkPrimary: Color,
    val inkSecondary: Color,
    val accent: Color,
    val green: Color,
    val amber: Color,
    val divider: Color
)

private val LightPalette = ApplePalette(
    canvas = Color(0xFFF2F2F7),
    card = Color(0xFFFFFFFF),
    cardSubtle = Color(0xFFE9E9EE),
    border = Color(0x12000000),
    inkPrimary = Color(0xFF1C1C1E),
    inkSecondary = Color(0xFF6E6E73),
    accent = Color(0xFF007AFF),
    green = Color(0xFF34C759),
    amber = Color(0xFFFF9500),
    divider = Color(0x14000000)
)

private val DarkPalette = ApplePalette(
    canvas = Color(0xFF000000),
    card = Color(0xFF1C1C1E),
    cardSubtle = Color(0xFF2C2C2E),
    border = Color(0x1AFFFFFF),
    inkPrimary = Color(0xFFF2F2F7),
    inkSecondary = Color(0xFF98989D),
    accent = Color(0xFF0A84FF),
    green = Color(0xFF30D158),
    amber = Color(0xFFFF9F0A),
    divider = Color(0x1FFFFFFF)
)

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val palette = if (dark) DarkPalette else LightPalette
            MaterialTheme(
                colorScheme = if (dark) {
                    darkColorScheme(
                        primary = palette.accent,
                        background = palette.canvas,
                        surface = palette.card
                    )
                } else {
                    lightColorScheme(
                        primary = palette.accent,
                        background = palette.canvas,
                        surface = palette.card
                    )
                }
            ) {
                HomeScreen(palette)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(p: ApplePalette) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val state by DaemonState.state.collectAsState()
    val peerName by DaemonState.peerName.collectAsState()
    val recent by DaemonState.recent.collectAsState()
    val receivedFiles by DaemonState.receivedFiles.collectAsState()
    val bgCapable by DaemonState.backgroundCapable.collectAsState()
    val outboundTransfer by DaemonState.outboundTransfer.collectAsState()
    val inboundTransfer by DaemonState.inboundTransfer.collectAsState()

    var bluetoothOn by remember { mutableStateOf(true) }
    var shizukuRunning by remember { mutableStateOf(false) }
    var shizukuAuthed by remember { mutableStateOf(false) }
    var batteryWhitelisted by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    var armedPushClip by remember { mutableStateOf(false) }

    LaunchedEffect(armedPushClip) {
        if (armedPushClip) {
            delay(3000)
            armedPushClip = false
        }
    }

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
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            NXLinkDaemonService.sendUris(context, uris)
            toast = if (uris.size == 1) "正在隔空投送到 Mac" else "正在批量投送 ${uris.size} 项到 Mac"
        }
    }

    val missingPermission = permissions.any {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    var hasCode by remember {
        mutableStateOf(CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: ""))
    }

    LaunchedEffect(Unit) {
        if (missingPermission) permissionLauncher.launch(permissions)
    }

    LaunchedEffect(Unit) {
        val btManager = context.getSystemService(BluetoothManager::class.java)
        val pm = context.getSystemService(PowerManager::class.java)
        while (true) {
            bluetoothOn = btManager?.adapter?.isEnabled == true
            shizukuRunning = ShizukuBridge.isRunning()
            shizukuAuthed = ShizukuBridge.isAuthorized()
            batteryWhitelisted = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            hasCode = CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: "")
            delay(1200)
        }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2200)
            toast = null
        }
    }

    val isRunning = NXLinkDaemonService.isRunning || state != LinkState.IDLE
    val heroStatusLabel = when {
        missingPermission -> "需要开启权限"
        !bluetoothOn -> "蓝牙未开启"
        !hasCode -> "等待配对 Mac"
        state == LinkState.ACTIVE -> "已连接"
        else -> state.label
    }
    val heroDeviceTitle = if (state == LinkState.ACTIVE) (peerName ?: "Mac") else null
    val heroSubtitle = when {
        missingPermission -> "允许蓝牙与通知后即可近场直连"
        !bluetoothOn -> "打开蓝牙即可自动发现附近的 Mac"
        !hasCode -> "点右上角设置粘贴 Mac 配对码即可绑定"
        state == LinkState.ACTIVE -> if (bgCapable) "后台全局剪贴板与隔空投送已就绪" else "前台剪贴板与隔空投送已就绪"
        else -> state.hint
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.canvas)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_nxlink_apple),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "NXLink",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                    color = p.inkPrimary
                )
                Spacer(Modifier.weight(1f))
                Surface(
                    onClick = { showSettings = true },
                    shape = CircleShape,
                    color = p.card,
                    border = BorderStroke(0.5.dp, p.border)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = null,
                            tint = p.inkPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "设置",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.inkPrimary
                        )
                    }
                }
            }

            // Continuity Hero Card (Device name wraps naturally up to 2 lines — never truncated!)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = p.card,
                border = BorderStroke(0.5.dp, p.border)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        StatusPulseOrb(state = state, palette = p)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (heroDeviceTitle != null) {
                                Text(
                                    text = heroStatusLabel,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.green
                                )
                                Text(
                                    text = heroDeviceTitle,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    lineHeight = 25.sp,
                                    color = p.inkPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            } else {
                                Text(
                                    text = heroStatusLabel,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    lineHeight = 24.sp,
                                    color = p.inkPrimary,
                                    maxLines = 2
                                )
                            }
                            Text(
                                text = heroSubtitle,
                                fontSize = 13.sp,
                                color = p.inkSecondary
                            )
                        }
                    }

                    // Mode & Security badges with crisp vector icons
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val modeTint = if (bgCapable || shizukuAuthed) p.green else p.amber
                        StatusPill(
                            icon = Icons.Rounded.Bolt,
                            text = if (bgCapable || shizukuAuthed) "后台全局同步" else "仅前台模式",
                            tint = modeTint,
                            onClick = if (!shizukuAuthed && shizukuRunning) {
                                { ShizukuBridge.requestPermission() }
                            } else null
                        )
                        StatusPill(
                            icon = Icons.Rounded.Lock,
                            text = "X25519 加密",
                            tint = p.accent
                        )
                    }

                    val primaryBtnColor by animateColorAsState(
                        targetValue = if (isRunning) p.cardSubtle else p.accent,
                        animationSpec = tween(240),
                        label = "primaryBtnBg"
                    )
                    val primaryBtnText = when {
                        missingPermission -> "允许权限"
                        !bluetoothOn -> "开启蓝牙"
                        !hasCode -> "填写配对码"
                        isRunning -> "暂停同步"
                        else -> "开启同步"
                    }

                    Button(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            when {
                                missingPermission -> permissionLauncher.launch(permissions)
                                !bluetoothOn -> runCatching {
                                    bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                }
                                !hasCode -> showSettings = true
                                isRunning -> {
                                    NXLinkDaemonService.stop(context)
                                    toast = "同步已暂停"
                                }
                                else -> {
                                    NXLinkDaemonService.start(context)
                                    toast = "正在寻找附近的 Mac"
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = primaryBtnColor,
                            contentColor = if (isRunning) p.inkPrimary else Color.White
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                    ) {
                        Text(
                            text = primaryBtnText,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Independent Outbound & Inbound Transfer Progress Cards (full-duplex, never conflict!)
            AnimatedVisibility(
                visible = outboundTransfer != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                outboundTransfer?.let { TransferCard(it, p) }
            }
            AnimatedVisibility(
                visible = inboundTransfer != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                inboundTransfer?.let { TransferCard(it, p) }
            }

            // Quick Actions (Spring-press tactile tiles with crisp vector icons)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ActionTile(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Rounded.ArrowUpward,
                    title = "批量隔空投送",
                    subtitle = "照片、视频与任意文件",
                    accent = p.accent,
                    palette = p,
                    enabled = state == LinkState.ACTIVE,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        filePickerLauncher.launch(arrayOf("*/*"))
                    }
                )
                ActionTile(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Rounded.ContentPasteGo,
                    title = if (armedPushClip) "再点一次确认" else "推送剪贴板",
                    subtitle = if (armedPushClip) "将立刻发到 Mac" else "双击确认防误发",
                    accent = if (armedPushClip) p.amber else p.green,
                    palette = p,
                    enabled = state == LinkState.ACTIVE,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (!armedPushClip) {
                            armedPushClip = true
                        } else {
                            armedPushClip = false
                            NXLinkDaemonService.sendCurrentClipboardNow(context)
                            toast = "已推送当前剪贴板到 Mac"
                        }
                    }
                )
            }

            // Actionable Setup Card (only shown when something needs 1-tap resolution)
            val needShizukuAuth = shizukuRunning && !shizukuAuthed
            val needBattery = !batteryWhitelisted
            if (needShizukuAuth || needBattery) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    color = p.card,
                    border = BorderStroke(0.5.dp, p.border)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (needShizukuAuth) {
                            ChecklistRow(
                                icon = Icons.Rounded.Shield,
                                title = "开启后台全局剪贴板",
                                subtitle = "允许 Shizuku 授权，切到其他应用也能自动同步",
                                actionLabel = "授权",
                                palette = p,
                                onClick = { ShizukuBridge.requestPermission() }
                            )
                        }
                        if (needShizukuAuth && needBattery) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 18.dp),
                                color = p.divider
                            )
                        }
                        if (needBattery) {
                            ChecklistRow(
                                icon = Icons.Rounded.BatteryChargingFull,
                                title = "加入电池白名单",
                                subtitle = "避免锁屏后系统休眠中断连接",
                                actionLabel = "去设置",
                                palette = p,
                                onClick = {
                                    @SuppressLint("BatteryLife")
                                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                        data = Uri.parse("package:${context.packageName}")
                                    }
                                    runCatching { context.startActivity(i) }
                                }
                            )
                        }
                    }
                }
            }

            // Received Files Card (1-tap open/preview so files are NEVER hard to find!)
            if (receivedFiles.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "已收文件",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = p.inkSecondary,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = p.card,
                        border = BorderStroke(0.5.dp, p.border)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            receivedFiles.take(5).forEachIndexed { idx, file ->
                                ReceivedFileRow(
                                    file = file,
                                    palette = p,
                                    onOpen = {
                                        val uri = file.savedUri
                                        if (uri != null) {
                                            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                                setDataAndType(uri, file.mimeType)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            runCatching { context.startActivity(viewIntent) }
                                                .onFailure { toast = "已保存在系统相册 / 下载目录" }
                                        }
                                    }
                                )
                                if (idx < receivedFiles.take(5).lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 18.dp),
                                        color = p.divider
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Recent Synced History
            if (recent.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "最近同步",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = p.inkSecondary,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = p.card,
                        border = BorderStroke(0.5.dp, p.border)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            recent.take(6).forEachIndexed { idx, clip ->
                                RecentClipRow(
                                    clip = clip,
                                    palette = p,
                                    onTap = {
                                        val copyText = clip.fullText
                                        if (!copyText.isNullOrEmpty()) {
                                            val cm = context.getSystemService(ClipboardManager::class.java)
                                            cm?.setPrimaryClip(ClipData.newPlainText("NXLink", copyText))
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            toast = "已复制到剪贴板"
                                        }
                                    }
                                )
                                if (idx < recent.take(6).lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 18.dp),
                                        color = p.divider
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }

        // Floating Apple Pill Toast
        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 24.dp)
        ) {
            toast?.let { msg ->
                Surface(
                    shape = CircleShape,
                    color = p.inkPrimary,
                    shadowElevation = 6.dp
                ) {
                    Text(
                        text = msg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = p.card,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }

    if (showSettings) {
        SettingsBottomSheet(
            palette = p,
            onDismiss = { showSettings = false },
            onSavedAndReconnect = {
                showSettings = false
                NXLinkDaemonService.stop(context)
                scope.launch {
                    delay(350)
                    NXLinkDaemonService.start(context)
                }
                toast = "已保存至系统密钥库，正在重连"
            }
        )
    }
}

@Composable
private fun StatusPulseOrb(state: LinkState, palette: ApplePalette) {
    val activeColor = when (state) {
        LinkState.ACTIVE -> palette.green
        LinkState.SCANNING, LinkState.CONNECTING, LinkState.HANDSHAKING -> palette.accent
        LinkState.ERROR -> palette.amber
        else -> palette.inkSecondary.copy(alpha = 0.45f)
    }
    val pulsing = state == LinkState.SCANNING || state == LinkState.CONNECTING || state == LinkState.HANDSHAKING || state == LinkState.ACTIVE
    val infinite = rememberInfiniteTransition(label = "orb")
    val pulseScale by infinite.animateFloat(
        initialValue = 1.0f,
        targetValue = if (state == LinkState.ACTIVE) 1.32f else 1.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (state == LinkState.ACTIVE) 2200 else 1300, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scale"
    )
    val pulseAlpha by infinite.animateFloat(
        initialValue = 0.36f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (state == LinkState.ACTIVE) 2200 else 1300, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "alpha"
    )

    Box(
        modifier = Modifier.size(46.dp),
        contentAlignment = Alignment.Center
    ) {
        if (pulsing) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .scale(pulseScale)
                    .clip(CircleShape)
                    .background(activeColor.copy(alpha = pulseAlpha))
            )
        }
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        listOf(activeColor.copy(alpha = 0.22f), activeColor.copy(alpha = 0.10f))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(activeColor)
            )
        }
    }
}

@Composable
private fun StatusPill(
    icon: ImageVector,
    text: String,
    tint: Color,
    onClick: (() -> Unit)? = null
) {
    Surface(
        modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
        shape = CircleShape,
        color = tint.copy(alpha = 0.13f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Text(text = text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = tint)
        }
    }
}

@Composable
private fun ActionTile(
    modifier: Modifier,
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    palette: ApplePalette,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "tileScale"
    )
    val alpha = if (enabled) 1f else 0.45f

    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier.scale(scale),
        shape = RoundedCornerShape(20.dp),
        color = palette.card,
        border = BorderStroke(0.5.dp, palette.border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.13f * alpha)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent.copy(alpha = alpha),
                    modifier = Modifier.size(19.dp)
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkPrimary.copy(alpha = alpha)
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = palette.inkSecondary.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TransferCard(progress: TransferProgress, p: ApplePalette) {
    val barColor = when {
        progress.error != null -> p.amber
        progress.completed -> p.green
        else -> p.accent
    }
    val meta = listOf(progress.transport, progress.batchLabel, progress.speedLabel)
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
    val thumbBitmap = remember(progress.thumbnailPath) {
        progress.thumbnailPath?.let { path ->
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            }.getOrNull()
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = p.card,
        border = BorderStroke(0.5.dp, p.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (thumbBitmap != null) {
                Image(
                    bitmap = thumbBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(barColor.copy(alpha = 0.13f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (progress.direction.contains("发")) Icons.Rounded.ArrowUpward else Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = barColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${progress.direction} · ${progress.error ?: progress.title}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.inkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = meta,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = barColor
                    )
                }
                LinearProgressIndicator(
                    progress = { progress.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(CircleShape),
                    color = barColor,
                    trackColor = p.cardSubtle
                )
            }
        }
    }
}

@Composable
private fun ChecklistRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String,
    palette: ApplePalette,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.accent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 12.sp, color = palette.inkSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Surface(
            shape = CircleShape,
            color = palette.accent.copy(alpha = 0.14f)
        ) {
            Text(
                text = actionLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.accent,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun ReceivedFileRow(file: ReceivedFileEntry, palette: ApplePalette, onOpen: () -> Unit) {
    val context = LocalContext.current
    val icon = when {
        file.mimeType.startsWith("image/") -> Icons.Rounded.Image
        file.mimeType.startsWith("video/") -> Icons.Rounded.VideoFile
        else -> Icons.Rounded.Description
    }
    val thumbBitmap = remember(file.savedUri) {
        val uri = file.savedUri
        if (uri != null && file.mimeType.startsWith("image/")) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                    BitmapFactory.decodeStream(stream, null, opts)?.asImageBitmap()
                }
            }.getOrNull()
        } else null
    }
    val sizeStr = when {
        file.sizeBytes >= 1024 * 1024 -> String.format("%.1f MB", file.sizeBytes / (1024.0 * 1024.0))
        file.sizeBytes >= 1024 -> String.format("%.0f KB", file.sizeBytes / 1024.0)
        else -> "${file.sizeBytes} B"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (thumbBitmap != null) {
            Image(
                bitmap = thumbBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accent.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = palette.accent, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file.fileName,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = palette.inkPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$sizeStr · ${file.time}",
                fontSize = 12.sp,
                color = palette.inkSecondary
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = null,
            tint = palette.accent,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun RecentClipRow(clip: RecentClip, palette: ApplePalette, onTap: () -> Unit) {
    val fromMac = clip.sourceTag == "Mac"
    val canCopy = !clip.isFile && !clip.fullText.isNullOrEmpty()
    var expanded by remember { mutableStateOf(false) }
    var justCopied by remember { mutableStateOf(false) }

    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(1500)
            justCopied = false
        }
    }

    val doCopy: () -> Unit = {
        if (canCopy) {
            justCopied = true
            onTap()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top
    ) {
        // Left + Center: 单击展开/收起全文（不触发复制）
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.Top
        ) {
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = if (fromMac) palette.accent.copy(alpha = 0.14f) else palette.green.copy(alpha = 0.14f),
                modifier = Modifier.padding(top = 1.dp)
            ) {
                Text(
                    text = clip.sourceTag,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (fromMac) palette.accent else palette.green,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = if (expanded && !clip.fullText.isNullOrEmpty()) clip.fullText else clip.preview,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = palette.inkPrimary,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.width(10.dp))

        // Right: 大号独立复制图标按钮 + 下方小字时间（仅点此处触发复制）
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (canCopy) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (justCopied) palette.green.copy(alpha = 0.16f)
                            else palette.cardSubtle.copy(alpha = 0.85f)
                        )
                        .clickable(onClick = doCopy),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (justCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "复制",
                        tint = if (justCopied) palette.green else palette.inkPrimary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Text(
                text = clip.time,
                fontSize = 10.5.sp,
                color = palette.inkSecondary
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBottomSheet(
    palette: ApplePalette,
    onDismiss: () -> Unit,
    onSavedAndReconnect: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var code by remember { mutableStateOf(NXLinkPrefs.masterKeyB64(context) ?: "") }
    var pauseScreenOff by remember { mutableStateOf(NXLinkPrefs.pauseWhenScreenOff(context)) }
    var skipSensitive by remember { mutableStateOf(NXLinkPrefs.skipSensitive(context)) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showKeyPlain by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.card,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "同步与安全设置",
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = palette.inkPrimary
            )

            SettingSwitchRow(
                title = "熄屏暂停同步",
                subtitle = "锁屏后停止轮询剪贴板，省电且防误触",
                checked = pauseScreenOff,
                palette = palette,
                onCheckedChange = {
                    pauseScreenOff = it
                    NXLinkPrefs.setPauseWhenScreenOff(context, it)
                }
            )

            HorizontalDivider(color = palette.divider)

            SettingSwitchRow(
                title = "拦截密码管理器敏感条目",
                subtitle = "普通密钥默认加密直传；仅拦截系统标记为敏感的密码",
                checked = skipSensitive,
                palette = palette,
                onCheckedChange = {
                    skipSensitive = it
                    NXLinkPrefs.setSkipSensitive(context, it)
                }
            )

            HorizontalDivider(color = palette.divider)

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Mac 配对码（Keystore 加密存储）",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.inkPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            val pasted = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.text?.toString()?.trim()
                            if (!pasted.isNullOrEmpty()) {
                                code = pasted
                                feedback = null
                            }
                        }
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = palette.accent, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("粘贴", fontSize = 13.sp, color = palette.accent)
                    }
                }
                OutlinedTextField(
                    value = code,
                    onValueChange = {
                        code = it
                        feedback = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (showKeyPlain) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKeyPlain = !showKeyPlain }) {
                            Icon(
                                imageVector = if (showKeyPlain) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showKeyPlain) "隐藏配对码" else "显示配对码",
                                tint = palette.inkSecondary
                            )
                        }
                    },
                    shape = RoundedCornerShape(14.dp)
                )
                feedback?.let {
                    Text(it, fontSize = 12.sp, color = palette.amber)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { showClearConfirm = true },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.cardSubtle,
                        contentColor = palette.inkPrimary
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                ) {
                    Text("清空", fontWeight = FontWeight.Medium)
                }
                Button(
                    onClick = {
                        val trimmed = code.trim()
                        if (!CryptoEngine.isMasterKeyValid(trimmed)) {
                            feedback = "配对码格式不完整"
                        } else {
                            NXLinkPrefs.saveMasterKey(context, trimmed)
                            onSavedAndReconnect()
                        }
                    },
                    modifier = Modifier
                        .weight(2f)
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = Color.White
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                ) {
                    Text("保存并重连", fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("确认清空配对码？", fontWeight = FontWeight.SemiBold) },
            text = { Text("清空后将暂停同步，需要重新粘贴 Mac 配对码才能恢复连接。") },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        NXLinkPrefs.clearMasterKey(context)
                        if (NXLinkDaemonService.isRunning) NXLinkDaemonService.stop(context)
                        code = ""
                        feedback = "已清空配对码"
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF3B30))
                ) {
                    Text("确认清空", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    palette: ApplePalette,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = palette.inkPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 12.sp, color = palette.inkSecondary)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = palette.green
            )
        )
    }
}
