package cythen.hyperdrop.ui.pages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cythen.hyperdrop.BuildConfig
import cythen.hyperdrop.pods.RfcommLog
import cythen.hyperdrop.utils.miuiStrongToast.data.OppoPodsAction
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_LOGS = 300

/** Every hooked host process that may emit RFCOMM debug logs. */
private val LOG_HOST_PACKAGES = listOf(
    "com.android.bluetooth",
    "com.xiaomi.bluetooth",
    "com.android.systemui",
    "com.android.settings",
    "com.milink.service",
    "com.moondroplab.moondrop.moondrop_app",
)

/** Frequently used GAIA payloads; sendDebugHex auto-frames bare payloads. */
private val HEX_PRESETS = listOf(
    "查电量" to "00 1D 1A 00",
    "查三路电量" to "00 1D 1A 01 01 02",
    "查ANC" to "00 1D 40 03",
    "查增益" to "00 1D 1E 01",
    "查指示灯" to "00 1D 26 01",
    "握手" to "00 0A 03 00",
)

private val entryTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

private data class RfcommDebugLogEntry(
    val seq: Long,
    val level: String,
    val tag: String,
    val source: String,
    val message: String,
    val atMs: Long,
)

private enum class Direction(val label: String) {
    ALL("全部"),
    SEND("SEND"),
    RECV("RECV"),
    FRAME("FRAME"),
    DEBUG("DEBUG"),
    STATE("STATE"),
}

private fun RfcommDebugLogEntry.direction(): Direction = when (tag.uppercase()) {
    "RFCOMM/TX" -> Direction.SEND
    "RFCOMM/RX" -> Direction.RECV
    "RFCOMM/FRAME" -> Direction.FRAME
    "RFCOMM/DEBUG" -> Direction.DEBUG
    else -> Direction.STATE
}

@Composable
fun RfcommDebugPage(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    clearRequest: Int = 0,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val logs = remember { mutableStateListOf<RfcommDebugLogEntry>() }
    val heldWhilePaused = remember { mutableStateListOf<RfcommDebugLogEntry>() }
    val sendHistory = remember { mutableStateListOf<String>() }
    val listState = rememberLazyListState()
    var paused by remember { mutableStateOf(false) }
    var directionFilter by remember { mutableStateOf(Direction.ALL) }
    var hexInput by remember { mutableStateOf("") }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = context.writeExport(uri, buildExportText(logs + heldWhilePaused))
        Toast.makeText(
            context,
            if (ok) "已导出到所选位置" else "导出失败",
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun appendEntries(entries: List<RfcommDebugLogEntry>) {
        if (paused) {
            heldWhilePaused.addAll(entries)
            while (heldWhilePaused.size > MAX_LOGS) heldWhilePaused.removeAt(0)
        } else {
            logs.addAll(entries)
            while (logs.size > MAX_LOGS) logs.removeAt(0)
        }
    }

    fun resumeFromPause() {
        paused = false
        if (heldWhilePaused.isNotEmpty()) {
            logs.addAll(heldWhilePaused)
            heldWhilePaused.clear()
            while (logs.size > MAX_LOGS) logs.removeAt(0)
        }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != OppoPodsAction.ACTION_RFCOMM_LOG) return
                // Best-effort anti-spoof: log broadcasts are package-targeted at this app.
                if (intent.getPackage() != BuildConfig.APPLICATION_ID) return
                val entries = intent.getParcelableArrayListExtra("entries", RfcommLog.Entry::class.java) ?: return
                appendEntries(
                    entries.map {
                        RfcommDebugLogEntry(it.seq, it.level, it.tag, it.source, it.message, it.atMs)
                    }
                )
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter(OppoPodsAction.ACTION_RFCOMM_LOG),
            Context.RECEIVER_EXPORTED,
        )
        LOG_HOST_PACKAGES.forEach { context.sendRfcommDebugBroadcast(OppoPodsAction.ACTION_RFCOMM_LOG_CONNECT, it) }
        // A simulated device session runs inside this process, so enable the local logger too.
        RfcommLog.setEnabled(true, context.applicationContext)
        onDispose {
            LOG_HOST_PACKAGES.forEach { context.sendRfcommDebugBroadcast(OppoPodsAction.ACTION_RFCOMM_LOG_DISCONNECT, it) }
            RfcommLog.setEnabled(false)
            context.unregisterReceiver(receiver)
        }
    }

    LaunchedEffect(clearRequest) {
        if (clearRequest > 0) {
            logs.clear()
            heldWhilePaused.clear()
            LOG_HOST_PACKAGES.forEach { context.sendRfcommDebugBroadcast(OppoPodsAction.ACTION_RFCOMM_LOG_CLEAR, it) }
            RfcommLog.clear()
        }
    }

    LaunchedEffect(logs.size, paused) {
        if (!paused && logs.isNotEmpty()) {
            listState.animateScrollBy(
                value = 50_000f,
                animationSpec = tween(durationMillis = 280),
            )
        }
    }

    val visibleLogs = if (directionFilter == Direction.ALL) logs else logs.filter { it.direction() == directionFilter }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(
                start = 12.dp,
                top = contentPadding.calculateTopPadding() + 12.dp,
                end = 12.dp,
                bottom = contentPadding.calculateBottomPadding() + 12.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Direction.entries.forEach { direction ->
                FilterChip(
                    label = direction.label,
                    selected = directionFilter == direction,
                    onClick = { directionFilter = direction },
                )
            }
            FilterChip(
                label = if (paused) "已暂停 (${heldWhilePaused.size})" else "暂停",
                selected = paused,
                onClick = { if (paused) resumeFromPause() else paused = true },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                text = "复制全部",
                onClick = {
                    clipboard.setText(AnnotatedString(buildExportText(logs + heldWhilePaused)))
                    Toast.makeText(context, "已复制全部日志", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "导出文件",
                onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    exportLauncher.launch("hyperdrop-rfcomm-$stamp.log")
                },
                modifier = Modifier.weight(1f),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (visibleLogs.isEmpty()) {
                item {
                    EmptyLogCard()
                }
            }
            items(visibleLogs) { entry ->
                RfcommLogCard(entry)
            }
        }

        if (sendHistory.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                sendHistory.forEach { hex ->
                    FilterChip(label = hex, selected = false, onClick = { hexInput = hex })
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HEX_PRESETS.forEach { (label, hex) ->
                FilterChip(label = label, selected = false, onClick = { hexInput = hex })
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HexInputField(
                value = hexInput,
                onValueChange = { hexInput = it.uppercase() },
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "发送",
                onClick = {
                    val hex = hexInput.trim()
                    if (hex.isNotEmpty()) {
                        context.sendRfcommDebugBroadcast(OppoPodsAction.ACTION_RFCOMM_DEBUG_SEND, "com.android.bluetooth") {
                            putExtra("hex", hex)
                        }
                        sendHistory.removeAll { it == hex }
                        sendHistory.add(0, hex)
                        while (sendHistory.size > 6) sendHistory.removeAt(sendHistory.lastIndex)
                        hexInput = ""
                    }
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

/** Text shared by copy-all and file export: header + every collected log entry in sequence order. */
private fun buildExportText(entries: List<RfcommDebugLogEntry>): String = buildString {
    appendLine("# HyperDrop RFCOMM log")
    appendLine("# version=${BuildConfig.VERSION_NAME}")
    appendLine("# exported=${entryTimeFormat.format(Date())}")
    appendLine("# format: seq time level/tag source message")
    entries.sortedBy { it.seq }.forEach { entry ->
        appendLine("${entry.seq} ${entryTimeFormat.format(Date(entry.atMs))} ${entry.level}/${entry.tag} ${entry.source} ${entry.message}")
    }
}

/** Write the export through a content:// URI granted by the system file picker (SAF). */
private fun Context.writeExport(uri: Uri, text: String): Boolean = runCatching {
    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
}.getOrDefault(false)

@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clickable(onClick = onClick)
            .background(
                if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.secondaryContainer,
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun EmptyLogCard() {
    Card {
        Text(
            text = "等待 RFCOMM 日志...",
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 14.sp,
        )
    }
}

@Composable
private fun RfcommLogCard(entry: RfcommDebugLogEntry) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val direction = entry.direction()
    Card(
        onClick = {
            val text = "${entryTimeFormat.format(Date(entry.atMs))} ${entry.level}/${entry.tag} ${entry.message}"
            clipboard.setText(AnnotatedString(text))
            Toast.makeText(context, "已复制日志", Toast.LENGTH_SHORT).show()
        }
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .background(levelColor(entry.level), RoundedCornerShape(5.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = entry.level.take(1),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                Text(
                    text = direction.label,
                    modifier = Modifier.padding(start = 8.dp),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = directionColor(entry),
                )
                if (entry.source != "app") {
                    Text(
                        text = entry.source,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .background(MiuixTheme.colorScheme.secondaryContainer, RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                        fontSize = 10.sp,
                        color = MiuixTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Text(
                    text = entry.tag,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Text(
                    text = entryTimeFormat.format(Date(entry.atMs)),
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = entry.message,
                modifier = Modifier.padding(top = 6.dp),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun HexInputField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .heightIn(min = 44.dp)
            .background(MiuixTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        textStyle = TextStyle(
            color = MiuixTheme.colorScheme.onSurface,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
        ),
        singleLine = true,
        decorationBox = { innerTextField ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = "HEX（payload 自动封帧）",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        fontSize = 14.sp,
                    )
                }
                innerTextField()
            }
        },
    )
}

private fun directionColor(entry: RfcommDebugLogEntry): Color = when (entry.direction()) {
    Direction.SEND -> Color(0xFF00A86B)
    Direction.RECV -> Color(0xFF1677FF)
    Direction.FRAME -> Color(0xFF7C4DFF)
    Direction.DEBUG -> Color(0xFF7C4DFF)
    Direction.STATE, Direction.ALL -> Color(0xFF6B7280)
}

private fun levelColor(level: String): Color = when (level.uppercase()) {
    "E", "C" -> Color(0xFFFF4D4F)
    "W" -> Color(0xFFFF9F0A)
    "I" -> Color(0xFF1677FF)
    "D" -> Color(0xFF7C4DFF)
    else -> Color(0xFF6B7280)
}

private fun Context.sendRfcommDebugBroadcast(action: String, targetPackage: String, fill: Intent.() -> Unit = {}) {
    Intent(action).apply {
        setPackage(targetPackage)
        addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        fill()
        sendBroadcast(this)
    }
}
