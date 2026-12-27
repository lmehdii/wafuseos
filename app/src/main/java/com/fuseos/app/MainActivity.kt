package com.fuseos.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by FuseRuntime.state.collectAsState()
            val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                FuseCoreService.start(this)
            }
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) FuseRuntime.serviceRef?.sendFileDelta(uri)
            }

            LaunchedEffect(Unit) {
                val req = buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Manifest.permission.BLUETOOTH_ADVERTISE)
                        add(Manifest.permission.BLUETOOTH_CONNECT)
                        add(Manifest.permission.BLUETOOTH_SCAN)
                    } else add(Manifest.permission.ACCESS_FINE_LOCATION)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    } else add(Manifest.permission.ACCESS_FINE_LOCATION)
                }.distinct().toTypedArray()
                perms.launch(req)
            }

            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF070B12),
                    surface = Color(0xFF0F1623),
                    primary = Color(0xFF38BDF8),
                    onPrimary = Color(0xFF041018)
                )
            ) {
                FuseV3Screen(
                    state = state,
                    onToggleService = {
                        if (state.serviceRunning) FuseCoreService.stop(this) else FuseCoreService.start(this)
                    },
                    onApprovePair = { FuseRuntime.serviceRef?.approvePair() },
                    onUnpair = { FuseRuntime.serviceRef?.unpair() },
                    onSendClip = { FuseRuntime.serviceRef?.sendClipboardText(it) },
                    onPickFile = { picker.launch(arrayOf("*/*")) },
                    onToggleStream = { FuseRuntime.serviceRef?.toggleScreenStream() },
                    onReleaseWfd = { FuseRuntime.serviceRef?.releaseWfd() },
                    onAttachSurface = { FuseRuntime.serviceRef?.attachVideoSurface(it) },
                    onDetachSurface = { FuseRuntime.serviceRef?.detachVideoSurface() },
                    onPointerMove = { x, y, p, tx, ty -> FuseRuntime.serviceRef?.sendPointerMove(x, y, p, tx, ty) },
                    onPointerBtn = { b, d, x, y -> FuseRuntime.serviceRef?.sendPointerBtn(b, d, x, y) }
                )
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun FuseV3Screen(
    state: FuseUiState,
    onToggleService: () -> Unit,
    onApprovePair: () -> Unit,
    onUnpair: () -> Unit,
    onSendClip: (String) -> Unit,
    onPickFile: () -> Unit,
    onToggleStream: () -> Unit,
    onReleaseWfd: () -> Unit,
    onAttachSurface: (android.view.Surface) -> Unit,
    onDetachSurface: () -> Unit,
    onPointerMove: (Float, Float, Float, Float, Float) -> Unit,
    onPointerBtn: (Int, Boolean, Float, Float) -> Unit
) {
    var clipDraft by remember { mutableStateOf("") }
    var fullscreen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070B12))
            .statusBarsPadding()
            .navigationBarsPadding()
            .then(if (fullscreen) Modifier else Modifier.verticalScroll(rememberScrollState()).padding(14.dp)),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!fullscreen) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("FuseOS v3", fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    Text(state.statusText, fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (state.wfdLive) Color(0xFF0C4A6E) else if (state.bleLive) Color(0xFF064E3B) else Color(0xFF1E293B)
                ) {
                    Text(
                        state.linkMode,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                        color = if (state.wfdLive) Color(0xFF38BDF8) else if (state.bleLive) Color(0xFF34D399) else Color(0xFFCBD5E1)
                    )
                }
            }

            val t = state.telemetry
            Surface(shape = RoundedCornerShape(10.dp), color = Color(0xFF0F1623), border = BorderStroke(1.dp, Color(0xFF1E293B))) {
                Text(
                    "${t.activePath} · PTA:${if (t.ptaBlePaused) "SLEPT" else "ON"} · ${t.fps} FPS · OWD ${"%.1f".format(t.queuingDelayMs)}ms · cwnd ${t.cwndKb}KB · Loss ${"%.1f".format(t.lossPct)}% · FEC R=${t.fecParity} (rec:${t.fecRecovered})",
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                    fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF38BDF8)
                )
            }

            if (state.pendingPairSas.isNotEmpty()) {
                Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFF172554), border = BorderStroke(1.dp, Color(0xFF38BDF8))) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pair with ${state.pendingPairName}", color = Color.White, fontWeight = FontWeight.Bold)
                        Text("Verify 6-digit SAS: ${state.pendingPairSas}", fontFamily = FontFamily.Monospace, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF38BDF8))
                        Button(onClick = onApprovePair, modifier = Modifier.fillMaxWidth()) { Text("Approve & Pin Device") }
                    }
                }
            }
        }

        var boxW by remember { mutableStateOf(1f) }
        var boxH by remember { mutableStateOf(1f) }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fullscreen) Modifier.fillMaxHeight() else Modifier.aspectRatio(state.videoAspect.coerceIn(1.0f, 2.4f)))
                .clip(RoundedCornerShape(if (fullscreen) 0.dp else 14.dp))
                .background(Color.Black)
                .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(if (fullscreen) 0.dp else 14.dp))
        ) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInteropFilter { ev ->
                        val nx = (ev.x / boxW).coerceIn(0f, 1f)
                        val ny = (ev.y / boxH).coerceIn(0f, 1f)
                        val isStylus = ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                        val btn = if (isStylus && (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) 2 else 1
                        val tilt = if (isStylus) Math.toDegrees(ev.getAxisValue(MotionEvent.AXIS_TILT).toDouble()).toFloat() else 0f
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                onPointerMove(nx, ny, ev.pressure, tilt, 0f)
                                onPointerBtn(btn, true, nx, ny)
                            }
                            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                                for (i in 0 until ev.historySize) {
                                    onPointerMove(
                                        (ev.getHistoricalX(i) / boxW).coerceIn(0f, 1f),
                                        (ev.getHistoricalY(i) / boxH).coerceIn(0f, 1f),
                                        ev.getHistoricalPressure(i), tilt, 0f
                                    )
                                }
                                onPointerMove(nx, ny, ev.pressure, tilt, 0f)
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                onPointerBtn(btn, false, nx, ny)
                            }
                        }
                        true
                    },
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) = onAttachSurface(h.surface)
                            override fun surfaceChanged(h: SurfaceHolder, fmt: Int, w: Int, ht: Int) {
                                boxW = w.coerceAtLeast(1).toFloat()
                                boxH = ht.coerceAtLeast(1).toFloat()
                            }
                            override fun surfaceDestroyed(h: SurfaceHolder) = onDetachSurface()
                        })
                    }
                }
            )
            Canvas(Modifier.fillMaxSize()) {
                if (state.localCursorX in 0f..1f && state.localCursorY in 0f..1f) {
                    drawCircle(Color(0xFF38BDF8), 8f, Offset(state.localCursorX * size.width, state.localCursorY * size.height), style = Stroke(2.5f))
                }
            }
            TextButton(onClick = { fullscreen = !fullscreen }, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                Text(if (fullscreen) "Exit" else "Full", color = Color(0xFF38BDF8), fontSize = 11.sp)
            }
        }

        if (!fullscreen) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onToggleStream, enabled = state.bleLive || state.wfdLive, modifier = Modifier.weight(1f)) {
                    Text(if (state.streaming) "Stop Display" else "HW Display")
                }
                OutlinedButton(onClick = onPickFile, enabled = state.bleLive || state.wfdLive, modifier = Modifier.weight(1f)) {
                    Text("FastCDC File", color = Color.White)
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onToggleService, modifier = Modifier.weight(1f)) {
                    Text(if (state.serviceRunning) "Stop Radio" else "Start Radio", color = Color.White)
                }
                if (state.wfdLive) {
                    OutlinedButton(onClick = onReleaseWfd, modifier = Modifier.weight(1f)) {
                        Text("Drop 5GHz WFD", color = Color(0xFFFBBF24))
                    }
                }
            }

            Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFF0F1623)) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Encrypted Clipboard (Lane 1)", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(value = clipDraft, onValueChange = { clipDraft = it }, placeholder = { Text("Paste text for PC…", fontSize = 12.sp) }, singleLine = true, modifier = Modifier.weight(1f))
                        Button(onClick = { onSendClip(clipDraft); clipDraft = "" }, enabled = (state.bleLive || state.wfdLive) && clipDraft.isNotBlank()) { Text("Send") }
                    }
                    if (state.lastClip.isNotBlank()) Text("Last: ${state.lastClip}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF94A3B8))
                    if (state.lastTransfer.isNotBlank()) Text(state.lastTransfer, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF34D399))
                }
            }

            if (state.pairedName.isNotBlank()) {
                TextButton(onClick = onUnpair, modifier = Modifier.align(Alignment.End)) {
                    Text("Unpair ${state.pairedName}", color = Color(0xFFF87171), fontSize = 12.sp)
                }
            }
        }
    }
}
