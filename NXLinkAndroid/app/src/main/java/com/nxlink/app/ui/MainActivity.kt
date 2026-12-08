package com.nxlink.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.Bluetooth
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxlink.app.R
import com.nxlink.app.ble.BleProximityClient.LinkState
import com.nxlink.app.clipboard.ShizukuBridge
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.service.DaemonState
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs
import com.nxlink.app.service.NXNotificationListenerService
import com.nxlink.app.service.ReceivedFileEntry
import com.nxlink.app.service.RecentClip
import com.nxlink.app.transfer.ActiveChannel
import com.nxlink.app.transfer.TransferProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private object ThumbCache {
    private val cache = LruCache<String, ImageBitmap>(48)
    fun get(key: String): ImageBitmap? = synchronized(cache) { cache.get(key) }
    fun put(key: String, bmp: ImageBitmap) = synchronized(cache) { cache.put(key, bmp) }
}

@Composable
private fun rememberAsyncThumbnail(uri: Uri?, filePath: String? = null): ImageBitmap? {
    val context = LocalContext.current
    val appCtx = remember(context) { context.applicationContext }
    val key = remember(uri, filePath) { uri?.toString() ?: filePath }
    val cached = remember(key) { key?.let { ThumbCache.get(it) } }
    val state = produceState<ImageBitmap?>(initialValue = cached, key1 = key) {
        if (key == null) {
            value = null
            return@produceState
        }
        ThumbCache.get(key)?.let {
            value = it
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            decodeThumbnailBitmap(appCtx, uri, filePath)
        }
        if (decoded != null) ThumbCache.put(key, decoded)
        value = decoded
    }
    return state.value
}

private fun decodeThumbnailBitmap(appCtx: Context, uri: Uri?, filePath: String?): ImageBitmap? {
    return runCatching {
        val src = when {
            uri != null && uri.scheme == "file" && uri.path != null -> ImageDecoder.createSource(File(uri.path!!))
            uri != null -> ImageDecoder.createSource(appCtx.contentResolver, uri)
            filePath != null -> ImageDecoder.createSource(File(filePath))
            else -> return null
        }
        ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val w = info.size.width.coerceAtLeast(1)
            val h = info.size.height.coerceAtLeast(1)
            val scale = maxOf(w, h).toFloat() / 96f
            val tw = if (scale > 1f) (w / scale).toInt().coerceAtLeast(1) else w
            val th = if (scale > 1f) (h / scale).toInt().coerceAtLeast(1) else h
            decoder.setTargetSize(tw, th)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.asImageBitmap()
    }.getOrNull()
}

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
    Color(0xFFF2F2F7), Color.White, Color(0xFFE9E9EE), Color(0x12000000),
    Color(0xFF1C1C1E), Color(0xFF6E6E73), Color(0xFF007AFF), Color(0xFF34C759), Color(0xFFFF9500), Color(0x14000000)
)

private val DarkPalette = ApplePalette(
    Color.Black, Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0x1AFFFFFF),
    Color(0xFFF2F2F7), Color(0xFF98989D), Color(0xFF0A84FF), Color(0xFF30D158), Color(0xFFFF9F0A), Color(0x1FFFFFFF)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handlePairingIntent(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            val palette = if (dark) DarkPalette else LightPalette
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(primary = palette.accent, background = palette.canvas, surface = palette.card)
                else lightColorScheme(primary = palette.accent, background = palette.canvas, surface = palette.card)
            ) {
                HomeScreen(palette)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && NXLinkDaemonService.isRunning) {
            NXLinkDaemonService.syncForegroundClipboard()
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val raw = intent?.dataString ?: return
        val key = CryptoEngine.extractPairingKey(raw) ?: return
        NXLinkPrefs.saveMasterKey(this, key)
        if (NXLinkDaemonService.isRunning) NXLinkDaemonService.reloadConfig(this)
        else NXLinkDaemonService.start(this)
        android.widget.Toast.makeText(this, "扫码配对成功，正在连接 Mac", android.widget.Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun AppleCard(p: ApplePalette, radius: Dp = 20.dp, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(radius),
        color = p.card,
        border = BorderStroke(0.5.dp, p.border)
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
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
    val sentFiles by DaemonState.sentFiles.collectAsState()
    val bgCapable by DaemonState.backgroundCapable.collectAsState()
    val outboundTransfer by DaemonState.outboundTransfer.collectAsState()
    val inboundTransfer by DaemonState.inboundTransfer.collectAsState()
    val activeChannel by DaemonState.activeChannel.collectAsState()
    val channelHint by DaemonState.channelHint.collectAsState()
    val apIsolationSuspected by DaemonState.apIsolationSuspected.collectAsState()

    var bluetoothOn by remember { mutableStateOf(true) }
    var shizukuRunning by remember { mutableStateOf(false) }
    var shizukuAuthed by remember { mutableStateOf(false) }
    var notifListenerGranted by remember { mutableStateOf(NXNotificationListenerService.isPermissionGranted(context)) }
    var notifSyncEnabled by remember { mutableStateOf(NXLinkPrefs.notificationSyncEnabled(context)) }
    var pairFingerprint by remember { mutableStateOf(NXLinkPrefs.pairFingerprint(context)) }
    var showPairing by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    var armedPushClip by remember { mutableStateOf(false) }
    var expandReceived by remember { mutableStateOf(false) }
    var expandSent by remember { mutableStateOf(false) }
    var expandRecent by remember { mutableStateOf(false) }

    val permissions = remember {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.POST_NOTIFICATIONS
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
            else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val filePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            NXLinkDaemonService.sendUris(context, uris)
            toast = if (uris.size == 1) "正在隔空投送到 Mac" else "正在批量投送 ${uris.size} 项到 Mac"
        }
    }
    var hasCode by remember { mutableStateOf(CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: "")) }
    val qrLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val key = res.data?.getStringExtra(QrScannerActivity.EXTRA_PAIRING_KEY) ?: return@rememberLauncherForActivityResult
        NXLinkPrefs.saveMasterKey(context, key)
        hasCode = true
        if (NXLinkDaemonService.isRunning) NXLinkDaemonService.reloadConfig(context)
        else NXLinkDaemonService.start(context)
        toast = "扫码配对成功，正在连接 Mac"
    }
    val cameraPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) qrLauncher.launch(Intent(context, QrScannerActivity::class.java))
        else toast = "需要相机权限才能扫码"
    }
    val openQrScanner: () -> Unit = {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            qrLauncher.launch(Intent(context, QrScannerActivity::class.java))
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val missingPermission = permissions.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    LaunchedEffect(Unit) {
        if (missingPermission) {
            permissionLauncher.launch(permissions)
        } else if (hasCode && !NXLinkDaemonService.isRunning) {
            NXLinkDaemonService.start(context)
        }
    }
    LaunchedEffect(armedPushClip) { if (armedPushClip) { delay(3000); armedPushClip = false } }
    LaunchedEffect(toast) { if (toast != null) { delay(2200); toast = null } }
    LaunchedEffect(Unit) {
        val btManager = context.getSystemService(BluetoothManager::class.java)
        while (true) {
            bluetoothOn = btManager?.adapter?.isEnabled == true
            shizukuRunning = ShizukuBridge.isRunning()
            shizukuAuthed = ShizukuBridge.isAuthorized()
            notifListenerGranted = NXNotificationListenerService.isPermissionGranted(context)
            notifSyncEnabled = NXLinkPrefs.notificationSyncEnabled(context)
            hasCode = CryptoEngine.isMasterKeyValid(NXLinkPrefs.masterKeyB64(context) ?: "")
            pairFingerprint = NXLinkPrefs.pairFingerprint(context)
            delay(1200)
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
        missingPermission -> "允许蓝牙与通知权限"
        !bluetoothOn -> "请开启蓝牙"
        !hasCode -> "请扫码或输入 6 位配对码"
        state == LinkState.ACTIVE -> if (notifSyncEnabled) "剪切板 · 文件投送 · 通知已就绪" else "剪切板 · 文件投送已就绪"
        else -> state.hint
    }

    Box(modifier = Modifier.fillMaxSize().background(p.canvas)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painter = painterResource(R.drawable.ic_nxlink_apple),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))
                )
                Spacer(Modifier.width(10.dp))
                Text("Laink", fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp, color = p.inkPrimary)
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(onClick = { showPairing = true }, shape = CircleShape, color = p.card, border = BorderStroke(0.5.dp, p.border)) {
                        Row(modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.QrCodeScanner, null, tint = p.accent, modifier = Modifier.size(15.dp))
                            Text("配对", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary)
                        }
                    }
                    Surface(onClick = { showSettings = true }, shape = CircleShape, color = p.card, border = BorderStroke(0.5.dp, p.border)) {
                        Row(modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Settings, null, tint = p.inkPrimary, modifier = Modifier.size(15.dp))
                            Text("设置", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary)
                        }
                    }
                }
            }

            AppleCard(p, radius = 22.dp) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val bgReady = bgCapable || shizukuAuthed
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatusPulseOrb(state, p)
                        AnimatedContent(
                            targetState = Triple(heroStatusLabel, heroDeviceTitle, heroSubtitle),
                            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(140)) },
                            modifier = Modifier.weight(1f),
                            label = "heroState"
                        ) { (statusLbl, devTitle, sub) ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                if (devTitle != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(statusLbl, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.green)
                                        Spacer(Modifier.weight(1f))
                                        if (bgReady) {
                                            StatusPill(Icons.Rounded.Bolt, "后台", p.green)
                                        }
                                        val channelIcon = when (activeChannel) {
                                            ActiveChannel.USB -> Icons.Rounded.Usb
                                            ActiveChannel.WIFI -> Icons.Rounded.Wifi
                                            else -> Icons.Rounded.Bluetooth
                                        }
                                        val channelTint = when {
                                            apIsolationSuspected -> p.amber
                                            activeChannel == ActiveChannel.USB -> p.green
                                            else -> p.accent
                                        }
                                        val channelLabel = when {
                                            apIsolationSuspected -> "蓝牙 · Wi-Fi隔离"
                                            activeChannel == ActiveChannel.NONE -> ActiveChannel.BLE.badge
                                            else -> activeChannel.badge
                                        }
                                        StatusPill(channelIcon, channelLabel, channelTint)
                                    }
                                    Text(devTitle, fontSize = 19.sp, fontWeight = FontWeight.Bold, lineHeight = 24.sp, color = p.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(statusLbl, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 23.sp, color = p.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        StatusPill(Icons.Rounded.Lock, "端到端加密", p.accent)
                                    }
                                }
                                Text(sub, fontSize = 12.5.sp, color = p.inkSecondary)
                            }
                        }
                    }

                    if (state == LinkState.ACTIVE && apIsolationSuspected) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = p.amber.copy(alpha = 0.12f)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Rounded.Wifi, null, tint = p.amber, modifier = Modifier.size(15.dp))
                                Text(
                                    text = channelHint ?: "Wi-Fi 已隔离互访，可切手机热点 / USB / Tailscale",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = p.amber
                                )
                            }
                        }
                    }

                    pairFingerprint?.let { fp ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = p.cardSubtle.copy(alpha = 0.72f)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Rounded.Shield, null, tint = p.accent, modifier = Modifier.size(16.dp))
                                Text(
                                    text = fp.safetyCode,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    color = p.inkPrimary
                                )
                            }
                        }
                    }

                    val primaryBtnColor by animateColorAsState(if (isRunning) p.cardSubtle else p.accent, tween(240), label = "btnBg")
                    val primaryBtnText = when {
                        missingPermission -> "允许权限"
                        !bluetoothOn -> "开启蓝牙"
                        !hasCode -> "配对 Mac"
                        isRunning -> "暂停同步"
                        else -> "开启同步"
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                when {
                                    missingPermission -> permissionLauncher.launch(permissions)
                                    !bluetoothOn -> runCatching { bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                                    !hasCode -> showPairing = true
                                    isRunning -> { NXLinkDaemonService.stop(context); toast = "同步已暂停" }
                                    else -> { NXLinkDaemonService.start(context); toast = "正在寻找附近的 Mac" }
                                }
                            },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(primaryBtnColor, if (isRunning) p.inkPrimary else Color.White),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                        ) {
                            Text(primaryBtnText, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (hasCode && isRunning && !missingPermission && bluetoothOn) {
                            Button(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    NXLinkDaemonService.reconnectAndReprobe(context)
                                    toast = "正在重连并探测通道"
                                },
                                modifier = Modifier.weight(1f).height(46.dp),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(p.accent.copy(alpha = 0.14f), p.accent),
                                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                            ) {
                                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("重连探测", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(outboundTransfer != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                outboundTransfer?.let { TransferCard(it, p) { NXLinkDaemonService.cancelTransfer(context, it.transferId) } }
            }
            AnimatedVisibility(inboundTransfer != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                inboundTransfer?.let { TransferCard(it, p) { NXLinkDaemonService.cancelTransfer(context, it.transferId) } }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionTile(Modifier.weight(1f), Icons.Rounded.ArrowUpward, "批量隔空投送", "照片、视频与任意文件", p.accent, p, state == LinkState.ACTIVE) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    filePickerLauncher.launch(arrayOf("*/*"))
                }
                ActionTile(
                    Modifier.weight(1f),
                    Icons.Rounded.ContentPasteGo,
                    if (armedPushClip) "再点一次确认" else "推送剪切板",
                    if (armedPushClip) "将立刻发到 Mac" else "双击确认防误发",
                    if (armedPushClip) p.amber else p.green,
                    p,
                    state == LinkState.ACTIVE
                ) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (!armedPushClip) {
                        armedPushClip = true
                    } else {
                        armedPushClip = false
                        NXLinkDaemonService.sendCurrentClipboardNow(context)
                        toast = "已推送当前剪切板到 Mac"
                    }
                }
            }

            if (receivedFiles.isNotEmpty()) {
                val shown = if (expandReceived) receivedFiles else receivedFiles.take(3)
                SectionList("已收文件", receivedFiles.size, expandReceived, { expandReceived = !expandReceived }, p) {
                    shown.forEachIndexed { idx, file ->
                        ReceivedFileRow(file, p) {
                            val uri = file.savedUri ?: return@ReceivedFileRow
                            val i = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, file.mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(i) }.onFailure { toast = "已保存在相册 / 下载目录" }
                        }
                        if (idx < shown.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                    }
                    if (receivedFiles.size > 3) {
                        HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                        FoldToggleRow(expandReceived, receivedFiles.size - 3, p) { expandReceived = !expandReceived }
                    }
                }
            }

            if (sentFiles.isNotEmpty()) {
                val shown = if (expandSent) sentFiles else sentFiles.take(3)
                SectionList("已发文件", sentFiles.size, expandSent, { expandSent = !expandSent }, p) {
                    shown.forEachIndexed { idx, file ->
                        ReceivedFileRow(file, p) {
                            val uri = file.savedUri
                            if (uri == null) {
                                toast = "已发送至 Mac 下载目录"
                                return@ReceivedFileRow
                            }
                            val i = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, file.mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(i) }.onFailure { toast = "已发送至 Mac 下载目录" }
                        }
                        if (idx < shown.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                    }
                    if (sentFiles.size > 3) {
                        HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                        FoldToggleRow(expandSent, sentFiles.size - 3, p) { expandSent = !expandSent }
                    }
                }
            }

            if (recent.isNotEmpty()) {
                val shown = if (expandRecent) recent else recent.take(3)
                SectionList("最近同步", recent.size, expandRecent, { expandRecent = !expandRecent }, p) {
                    shown.forEachIndexed { idx, clip ->
                        RecentClipRow(clip, p) {
                            val copyText = clip.fullText ?: return@RecentClipRow
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Laink", copyText))
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            toast = "已复制到剪切板"
                        }
                        if (idx < shown.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                    }
                    if (recent.size > 3) {
                        HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = p.divider)
                        FoldToggleRow(expandRecent, recent.size - 3, p) { expandRecent = !expandRecent }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }

        AnimatedVisibility(
            visible = toast != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 24.dp)
        ) {
            toast?.let { msg ->
                Surface(shape = CircleShape, color = p.inkPrimary, shadowElevation = 6.dp) {
                    Text(msg, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.card, modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp))
                }
            }
        }
    }

    if (showPairing) {
        PairingBottomSheet(
            p = p,
            onScanQr = { showPairing = false; openQrScanner() },
            onDismiss = { showPairing = false },
            onSavedAndReconnect = {
                hasCode = true
                pairFingerprint = NXLinkPrefs.pairFingerprint(context)
                showPairing = false
                if (NXLinkDaemonService.isRunning) NXLinkDaemonService.reloadConfig(context)
                else NXLinkDaemonService.start(context)
                toast = "已保存并重连"
            }
        )
    }

    if (showSettings) {
        SettingsBottomSheet(
            p = p,
            shizukuRunning = shizukuRunning,
            shizukuAuthed = shizukuAuthed,
            notifListenerGranted = notifListenerGranted,
            onNotifSyncChanged = { notifSyncEnabled = it },
            onToast = { toast = it },
            onDismiss = { showSettings = false }
        )
    }
}

@Composable
private fun FoldToggleRow(expanded: Boolean, hiddenCount: Int, p: ApplePalette, onToggle: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 11.dp), contentAlignment = Alignment.Center) {
        Text(
            if (expanded) "收起" else "展开其余 $hiddenCount 项",
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = p.accent
        )
    }
}

@Composable
private fun SectionList(
    title: String,
    totalCount: Int,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    p: ApplePalette,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.inkSecondary)
            Spacer(Modifier.weight(1f))
            if (totalCount > 3) {
                Surface(
                    onClick = onToggleExpand,
                    shape = CircleShape,
                    color = p.card,
                    border = BorderStroke(0.5.dp, p.border)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            if (expanded) "收起" else "展开($totalCount)",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.accent
                        )
                        Icon(
                            if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            null,
                            tint = p.accent,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }
        AppleCard(p, content = content)
    }
}

@Composable
private fun StatusPulseOrb(state: LinkState, p: ApplePalette) {
    val activeColor = when (state) {
        LinkState.ACTIVE -> p.green
        LinkState.SCANNING, LinkState.CONNECTING, LinkState.HANDSHAKING -> p.accent
        LinkState.ERROR -> p.amber
        else -> p.inkSecondary.copy(alpha = 0.45f)
    }
    val pulsing = state != LinkState.IDLE && state != LinkState.ERROR && state != LinkState.STANDBY
    val infinite = rememberInfiniteTransition(label = "orb")
    val pulseScale by infinite.animateFloat(
        1f, if (state == LinkState.ACTIVE) 1.32f else 1.55f,
        infiniteRepeatable(tween(if (state == LinkState.ACTIVE) 2200 else 1300, easing = FastOutSlowInEasing), RepeatMode.Restart), label = "s"
    )
    val pulseAlpha by infinite.animateFloat(
        0.36f, 0f,
        infiniteRepeatable(tween(if (state == LinkState.ACTIVE) 2200 else 1300, easing = FastOutSlowInEasing), RepeatMode.Restart), label = "a"
    )
    Box(modifier = Modifier.size(46.dp), contentAlignment = Alignment.Center) {
        if (pulsing) Box(Modifier.size(34.dp).scale(pulseScale).clip(CircleShape).background(activeColor.copy(alpha = pulseAlpha)))
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(Brush.linearGradient(listOf(activeColor.copy(0.22f), activeColor.copy(0.10f)))),
            contentAlignment = Alignment.Center
        ) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(activeColor))
        }
    }
}

@Composable
private fun StatusPill(icon: ImageVector, text: String, tint: Color, onClick: (() -> Unit)? = null) {
    Surface(modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier, shape = CircleShape, color = tint.copy(alpha = 0.13f)) {
        Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(13.dp))
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = tint)
        }
    }
}

@Composable
private fun ActionTile(modifier: Modifier, icon: ImageVector, title: String, subtitle: String, accent: Color, p: ApplePalette, enabled: Boolean, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed && enabled) 0.96f else 1f, spring(stiffness = Spring.StiffnessMediumLow), label = "tile")
    val alpha = if (enabled) 1f else 0.45f
    Surface(onClick = onClick, enabled = enabled, interactionSource = src, modifier = modifier.scale(scale), shape = RoundedCornerShape(20.dp), color = p.card, border = BorderStroke(0.5.dp, p.border)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.13f * alpha)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = accent.copy(alpha = alpha), modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.height(2.dp))
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = p.inkPrimary.copy(alpha = alpha))
            Text(subtitle, fontSize = 12.sp, color = p.inkSecondary.copy(alpha = alpha), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TransferCard(progress: TransferProgress, p: ApplePalette, onCancel: (() -> Unit)? = null) {
    val barColor = when {
        progress.error != null -> p.amber
        progress.completed -> p.green
        else -> p.accent
    }
    val smoothProgress by animateFloatAsState(progress.progress.coerceIn(0f, 1f), tween(180), label = "prog")
    val meta = listOf(progress.transport, progress.batchLabel, progress.speedLabel).filter { it.isNotEmpty() }.joinToString(" · ")
    val thumbBitmap = rememberAsyncThumbnail(uri = null, filePath = progress.thumbnailPath)
    val canCancel = onCancel != null && !progress.completed && progress.error == null && progress.transferId.isNotEmpty() && !progress.transferId.startsWith("queue_")
    AppleCard(p) {
        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (thumbBitmap != null) {
                Image(bitmap = thumbBitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
            } else {
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(barColor.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
                    Icon(if (progress.direction.contains("发")) Icons.Rounded.ArrowUpward else Icons.Rounded.FolderOpen, null, tint = barColor, modifier = Modifier.size(20.dp))
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${progress.direction} · ${progress.error ?: progress.title}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Text(meta, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = barColor)
                }
                LinearProgressIndicator(progress = { smoothProgress }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape), color = barColor, trackColor = p.cardSubtle)
            }
            if (canCancel) {
                Box(
                    modifier = Modifier.size(28.dp).clip(CircleShape).background(p.cardSubtle).clickable { onCancel?.invoke() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("×", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = p.inkSecondary)
                }
            }
        }
    }
}

@Composable
private fun ChecklistRow(icon: ImageVector, title: String, subtitle: String, actionLabel: String, p: ApplePalette, onClick: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(p.accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = p.accent, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 12.sp, color = p.inkSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Surface(shape = CircleShape, color = p.accent.copy(alpha = 0.14f)) {
            Text(actionLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.accent, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        }
    }
}

@Composable
private fun ReceivedFileRow(file: ReceivedFileEntry, p: ApplePalette, onOpen: () -> Unit) {
    val icon = when {
        file.mimeType.startsWith("image/") -> Icons.Rounded.Image
        file.mimeType.startsWith("video/") -> Icons.Rounded.VideoFile
        else -> Icons.Rounded.Description
    }
    val thumbSource = file.thumbnailUri ?: if (file.mimeType.startsWith("image/")) file.savedUri else null
    val thumbBitmap = rememberAsyncThumbnail(uri = thumbSource)
    val sizeStr = when {
        file.sizeBytes >= 1024 * 1024 -> String.format("%.1f MB", file.sizeBytes / (1024.0 * 1024.0))
        file.sizeBytes >= 1024 -> String.format("%.0f KB", file.sizeBytes / 1024.0)
        else -> "${file.sizeBytes} B"
    }
    Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (thumbBitmap != null) {
            Image(bitmap = thumbBitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
        } else {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(p.accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = p.accent, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(file.fileName, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$sizeStr · ${file.time}", fontSize = 12.sp, color = p.inkSecondary)
        }
        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = p.accent, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun RecentClipRow(clip: RecentClip, p: ApplePalette, onCopy: () -> Unit) {
    val fromMac = clip.sourceTag == "Mac"
    val canCopy = !clip.isFile && !clip.fullText.isNullOrEmpty()
    var expanded by remember { mutableStateOf(false) }
    var justCopied by remember { mutableStateOf(false) }
    LaunchedEffect(justCopied) { if (justCopied) { delay(1500); justCopied = false } }
    val thumbBitmap = rememberAsyncThumbnail(uri = clip.thumbnailUri)

    Row(modifier = Modifier.fillMaxWidth().animateContentSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
        Row(modifier = Modifier.weight(1f).clickable { expanded = !expanded }, verticalAlignment = Alignment.Top) {
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = if (fromMac) p.accent.copy(alpha = 0.14f) else p.green.copy(alpha = 0.14f),
                modifier = Modifier.width(44.dp).padding(top = 1.dp)
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 4.dp)) {
                    Text(clip.sourceTag, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (fromMac) p.accent else p.green)
                }
            }
            Spacer(Modifier.width(10.dp))
            if (thumbBitmap != null) {
                Image(bitmap = thumbBitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)))
                Spacer(Modifier.width(10.dp))
            }
            Text(
                text = if (expanded && !clip.fullText.isNullOrEmpty()) clip.fullText else clip.preview,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = p.inkPrimary,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (canCopy) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (justCopied) p.green.copy(alpha = 0.16f) else p.cardSubtle.copy(alpha = 0.85f))
                        .clickable { justCopied = true; onCopy() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (justCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, "复制", tint = if (justCopied) p.green else p.inkPrimary, modifier = Modifier.size(19.dp))
                }
            }
            Text(clip.time, fontSize = 10.5.sp, color = p.inkSecondary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairingBottomSheet(
    p: ApplePalette,
    onScanQr: () -> Unit,
    onDismiss: () -> Unit,
    onSavedAndReconnect: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var code by remember { mutableStateOf(NXLinkPrefs.masterKeyB64(context) ?: "") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showKeyPlain by remember { mutableStateOf(false) }
    val resolvedKey = remember(code) { CryptoEngine.extractPairingKey(code) }
    val previewFp = remember(resolvedKey) { resolvedKey?.let { CryptoEngine.pairFingerprintFromBase64(it) } }
    val isPinInput = remember(code) {
        val stripped = code.trim()
        stripped.isNotEmpty() && stripped.length <= 10 && stripped.all { it.isDigit() || it == ' ' || it == '-' }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = p.card, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("配对 Mac", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.inkPrimary)
            Button(
                onClick = onScanQr,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(p.accent.copy(alpha = 0.12f), p.accent),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
            ) {
                Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("扫码配对", fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("6 位配对码或密钥", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    val pasted = context.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
                    if (!pasted.isNullOrEmpty()) { code = pasted; feedback = null }
                }) {
                    Icon(Icons.Rounded.ContentCopy, null, tint = p.accent, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("粘贴", fontSize = 13.sp, color = p.accent)
                }
            }
            OutlinedTextField(
                value = code,
                onValueChange = { code = it; feedback = null },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("123 456", color = p.inkSecondary.copy(alpha = 0.6f)) },
                visualTransformation = if (showKeyPlain || isPinInput) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    if (!isPinInput) {
                        IconButton(onClick = { showKeyPlain = !showKeyPlain }) {
                            Icon(if (showKeyPlain) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, tint = p.inkSecondary)
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp)
            )
            previewFp?.let { fp ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = p.cardSubtle.copy(alpha = 0.75f)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Shield, null, tint = p.accent, modifier = Modifier.size(16.dp))
                        Text("安全码", fontSize = 12.5.sp, color = p.inkSecondary)
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = fp.digits,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            color = p.inkPrimary
                        )
                    }
                }
            }
            feedback?.let { Text(it, fontSize = 12.sp, color = p.amber) }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { showClearConfirm = true },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(p.cardSubtle, p.inkPrimary),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                ) { Text("清空", fontWeight = FontWeight.Medium) }
                Button(
                    onClick = {
                        val keyB64 = CryptoEngine.extractPairingKey(code)
                        if (keyB64 == null) feedback = "请输入 6 位数字配对码或有效密钥"
                        else { NXLinkPrefs.saveMasterKey(context, keyB64); onSavedAndReconnect() }
                    },
                    modifier = Modifier.weight(2f).height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(p.accent, Color.White),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                ) { Text("保存并重连", fontWeight = FontWeight.SemiBold) }
            }
            Spacer(Modifier.height(10.dp))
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
                ) { Text("确认清空", color = Color.White) }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("取消") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBottomSheet(
    p: ApplePalette,
    shizukuRunning: Boolean,
    shizukuAuthed: Boolean,
    notifListenerGranted: Boolean,
    onNotifSyncChanged: (Boolean) -> Unit,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pauseScreenOff by remember { mutableStateOf(NXLinkPrefs.pauseWhenScreenOff(context)) }
    var skipSensitive by remember { mutableStateOf(NXLinkPrefs.skipSensitive(context)) }
    var syncMacClipImages by remember { mutableStateOf(NXLinkPrefs.syncMacClipImages(context)) }
    var notifSyncEnabled by remember { mutableStateOf(NXLinkPrefs.notificationSyncEnabled(context)) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = p.card, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("同步与安全设置", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.inkPrimary)
            SettingSwitchRow("验证码通知同步", "", notifSyncEnabled, p) { enabled ->
                notifSyncEnabled = enabled
                NXLinkPrefs.setNotificationSyncEnabled(context, enabled)
                onNotifSyncChanged(enabled)
                if (enabled && !notifListenerGranted) {
                    NXNotificationListenerService.openPermissionSettings(context)
                }
            }
            if (!notifListenerGranted) {
                ChecklistRow(
                    Icons.Rounded.Notifications,
                    "通知读取权限",
                    "未授权",
                    "去授权",
                    p
                ) { NXNotificationListenerService.openPermissionSettings(context) }
            }
            HorizontalDivider(color = p.divider)
            SettingSwitchRow("熄屏暂停同步", "", pauseScreenOff, p) {
                pauseScreenOff = it; NXLinkPrefs.setPauseWhenScreenOff(context, it)
            }
            HorizontalDivider(color = p.divider)
            SettingSwitchRow("拦截敏感密码条目", "", skipSensitive, p) {
                skipSensitive = it; NXLinkPrefs.setSkipSensitive(context, it)
            }
            HorizontalDivider(color = p.divider)
            SettingSwitchRow("Mac 剪切板截图同步", "", syncMacClipImages, p) {
                syncMacClipImages = it; NXLinkPrefs.setSyncMacClipImages(context, it)
            }
            HorizontalDivider(color = p.divider)

            if (shizukuAuthed) {
                ChecklistRow(
                    Icons.Rounded.Bolt,
                    "Shizuku 后台同步",
                    "已授权",
                    "运行中",
                    p
                ) { onToast("Shizuku 后台同步运行中") }
            } else if (shizukuRunning) {
                ChecklistRow(
                    Icons.Rounded.Shield,
                    "Shizuku 后台同步",
                    "待授权",
                    "授权",
                    p
                ) { ShizukuBridge.requestPermission() }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun SettingSwitchRow(title: String, subtitle: String = "", checked: Boolean, p: ApplePalette, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = p.inkPrimary)
            if (subtitle.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, fontSize = 12.sp, color = p.inkSecondary)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = p.green))
    }
}
