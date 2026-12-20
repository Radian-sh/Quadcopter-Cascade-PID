package com.banumusateam.digitalpid

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var flightController: QuadcopterFlightController? = null
    private var crashLog: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            flightController = QuadcopterFlightController(this)
            flightController?.startController()
        } catch (e: Exception) {
            crashLog = e.stackTraceToString()
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (crashLog != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp)
                        ) {
                            Text("APP CRASHED!", color = Color.Red, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(crashLog!!, color = Color.DarkGray, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                    } else {
                        flightController?.let { UnifiedQuadcopterScreen(it) }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        flightController?.stopAll()
    }
}

@Composable
fun UnifiedQuadcopterScreen(fc: QuadcopterFlightController) {
    val telemetry by fc.telemetry.collectAsState()
    val usbStatus by fc.usbController.connectionStatus.collectAsState()
    val isUsbConnected by fc.usbController.isConnected.collectAsState()
    val isHandshakeConnected by fc.usbController.isHandshakeConnected.collectAsState()
    var baudRateInput by remember { mutableStateOf("115200") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // =====================================================================
        // 1. TOP WINDOW: USB OTG SERIAL CONNECTION & HARDWARE HANDSHAKE
        // =====================================================================
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("USB Serial Connection (Arduino / STM32)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text(
                    text = "Status: $usbStatus",
                    color = when {
                        isHandshakeConnected -> Color(0xFF2E7D32)
                        isUsbConnected -> Color(0xFFEF6C00)
                        else -> Color.Gray
                    },
                    fontSize = 13.sp
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = baudRateInput,
                        onValueChange = { baudRateInput = it },
                        label = { Text("Baud Rate") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        enabled = !isUsbConnected
                    )
                    Button(
                        onClick = {
                            fc.usbController.toggleConnection(baudRateInput.toIntOrNull() ?: 115200)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isUsbConnected) Color(0xFFC62828) else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(if (isUsbConnected) "Disconnect USB" else "Connect USB")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = isHandshakeConnected,
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = Color(0xFF2E7D32),
                            uncheckedColor = Color.Gray,
                            checkmarkColor = Color.White
                        )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isHandshakeConnected) {
                            "Hardware Handshake: CONNECTED"
                        } else {
                            "Hardware Handshake: NOT CONNECTED"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        color = if (isHandshakeConnected) Color(0xFF2E7D32) else Color.DarkGray
                    )
                }
            }
        }

        // =====================================================================
        // 2. SERVER WINDOW (BETWEEN USB AND SECTION 1 PITCH AXIS CONTROL)
        // =====================================================================
        RateServerControlCard(fc.rateServer)

        // =====================================================================
        // 3. ALL THREE ANGLES IN ONE UNIFIED SECTION VIEW
        // =====================================================================
        AxisControlSection("SECTION 1: PITCH AXIS CONTROL", fc.pitchController, telemetry.pitch)
        AxisControlSection("SECTION 2: ROLL AXIS CONTROL", fc.rollController, telemetry.roll)
        AxisControlSection("SECTION 3: YAW AXIS CONTROL", fc.yawController, telemetry.yaw)
    }
}

@Composable
fun RateServerControlCard(server: RateTelemetryServer) {
    val context = LocalContext.current
    val isServerRunning by server.isServerRunning.collectAsState()
    val serverStatus by server.serverStatus.collectAsState()
    val serverUrl by server.serverUrl.collectAsState()
    val isHotspotOn by server.isHotspotOn.collectAsState()
    val hotspotStatus by server.hotspotStatus.collectAsState()
    val detectedIp by server.detectedIp.collectAsState()

    var ipInput by remember { mutableStateOf(detectedIp) }
    var sampleTimeInput by remember { mutableStateOf(RateTelemetryServer.DEFAULT_SAMPLE_TIME_MS.toString()) }

    // Automatically refresh IP text box when Hotspot provides a new IP
    LaunchedEffect(detectedIp) {
        if (!isServerRunning && detectedIp.isNotBlank()) {
            ipInput = detectedIp
        }
    }

    // Runtime permission launcher for Android LocalOnlyHotspot
    val hotspotPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            server.startHotspot()
        }
    }

    val requiredHotspotPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Angular Rate Web Server & Hotspot (Pitch / Roll / Yaw)",
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )

            Text(
                text = "Server: $serverStatus",
                color = if (isServerRunning) Color(0xFF2E7D32) else Color.Gray,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )

            if (serverUrl.isNotEmpty()) {
                Text(
                    text = "Open in Browser: $serverUrl",
                    color = Color(0xFF1565C0),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            Text(
                text = hotspotStatus,
                color = if (isHotspotOn) Color(0xFF2E7D32) else Color.DarkGray,
                fontSize = 12.sp
            )

            // IP Address and Sampling Time Text Boxes
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = ipInput,
                    onValueChange = { ipInput = it },
                    label = { Text("Server IP Address") },
                    modifier = Modifier.weight(1.3f),
                    singleLine = true,
                    enabled = !isServerRunning
                )
                OutlinedTextField(
                    value = sampleTimeInput,
                    onValueChange = {
                        sampleTimeInput = it
                        val parsed = it.toLongOrNull()
                        if (parsed != null && parsed >= 10L) {
                            server.updateSampleTime(parsed)
                        }
                    },
                    label = { Text("Sample (ms)") },
                    modifier = Modifier.weight(0.9f),
                    singleLine = true
                )
            }

            // Server ON/OFF and Hotspot Permission + ON/OFF Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val dtMs = (sampleTimeInput.toLongOrNull() ?: 100L).coerceIn(10L, 5000L)
                        sampleTimeInput = dtMs.toString()
                        server.toggleServer(ipInput, dtMs)
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isServerRunning) Color(0xFFC62828) else Color(0xFF2E7D32)
                    )
                ) {
                    Text(if (isServerRunning) "Server: OFF" else "Server: ON")
                }

                Button(
                    onClick = {
                        if (isHotspotOn) {
                            server.stopHotspot()
                        } else {
                            val hasAll = requiredHotspotPermissions.all { perm ->
                                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
                            }
                            if (hasAll) {
                                server.startHotspot()
                            } else {
                                hotspotPermissionLauncher.launch(requiredHotspotPermissions)
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isHotspotOn) Color(0xFFEF6C00) else MaterialTheme.colorScheme.secondary
                    )
                ) {
                    Text(if (isHotspotOn) "Hotspot: OFF" else "Hotspot: ON")
                }
            }
        }
    }
}

@Composable
fun AxisControlSection(title: String, axis: CascadeAxisController, telemetry: AxisTelemetry) {
    var desiredAngle by remember(axis) { mutableStateOf(axis.desiredAngle.toString()) }
    var kpInner by remember(axis) { mutableStateOf(axis.anglePID.kp.toString()) }
    var kiInner by remember(axis) { mutableStateOf(axis.anglePID.ki.toString()) }
    var kdInner by remember(axis) { mutableStateOf(axis.anglePID.kd.toString()) }
    var dtInner by remember(axis) { mutableStateOf(axis.sampleTimeAngleMs.toString()) }
    var minSatInner by remember(axis) { mutableStateOf(axis.anglePID.minOutput.toString()) }
    var maxSatInner by remember(axis) { mutableStateOf(axis.anglePID.maxOutput.toString()) }
    var enableInner by remember(axis) { mutableStateOf(axis.enableAngle) }

    // Butterworth LPF states (at Inner PID output)
    var filterCutoffHz by remember(axis) { mutableStateOf(axis.innerFilterCutoffHz.toString()) }
    var filterOrder by remember(axis) { mutableStateOf(axis.innerFilterOrder.toString()) }
    var enableFilter by remember(axis) { mutableStateOf(axis.enableInnerFilter) }

    var kpOuter by remember(axis) { mutableStateOf(axis.ratePID.kp.toString()) }
    var kiOuter by remember(axis) { mutableStateOf(axis.ratePID.ki.toString()) }
    var kdOuter by remember(axis) { mutableStateOf(axis.ratePID.kd.toString()) }
    var dtOuter by remember(axis) { mutableStateOf(axis.sampleTimeRateMs.toString()) }
    var minSatOuter by remember(axis) { mutableStateOf(axis.ratePID.minOutput.toString()) }
    var maxSatOuter by remember(axis) { mutableStateOf(axis.ratePID.maxOutput.toString()) }
    var enableOuter by remember(axis) { mutableStateOf(axis.enableRate) }

    val previewTsMs = (dtInner.toLongOrNull() ?: axis.sampleTimeAngleMs).coerceAtLeast(1L)
    val previewFsHz = 1000.0 / previewTsMs.toDouble()
    val previewNyquistHz = previewFsHz / 2.0

    OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, color = MaterialTheme.colorScheme.primary)

            // 1. TOP WINDOWS: ANGLE & ANGULAR SPEED (Updated every 400ms)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryWindow(
                    label = "ANGLE (deg)",
                    value = String.format(Locale.US, "%.2f°", telemetry.measuredAngle),
                    subLabel = String.format(Locale.US, "Target: %.2f°", axis.desiredAngle),
                    modifier = Modifier.weight(1f)
                )
                TelemetryWindow(
                    label = "ANGULAR SPEED (deg/s)",
                    value = String.format(Locale.US, "%.2f °/s", telemetry.measuredRate),
                    subLabel = String.format(Locale.US, "LPF Rate Cmd: %.2f", telemetry.anglePIDOutput),
                    modifier = Modifier.weight(1f)
                )
            }

            // 2. DEDICATED BOX FOR ANGLE ERROR (Desired Angle - Measured Angle)
            TelemetryWindow(
                label = "${axis.axisName} ANGLE ERROR (Desired - Measured)",
                value = String.format(Locale.US, "%.2f°", telemetry.angleError),
                subLabel = String.format(
                    Locale.US,
                    "Desired: %.2f° | Measured: %.2f°",
                    axis.desiredAngle,
                    telemetry.measuredAngle
                ),
                valueColor = Color(0xFFFFD54F),
                modifier = Modifier.fillMaxWidth()
            )

            // 3. DESIRED ANGLE SETPOINT INPUT
            OutlinedTextField(
                value = desiredAngle,
                onValueChange = {
                    desiredAngle = it
                    axis.desiredAngle = it.toDoubleOrNull() ?: 0.0
                },
                label = { Text("Desired Angle Setpoint (deg)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            HorizontalDivider()

            // 4. INNER PID (ANGLE LOOP)
            Text("Inner PID (Angle Control)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(kpInner, { kpInner = it }, label = { Text("Kp") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(kiInner, { kiInner = it }, label = { Text("Ki") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(kdInner, { kdInner = it }, label = { Text("Kd") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(minSatInner, { minSatInner = it }, label = { Text("Min Sat") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(maxSatInner, { maxSatInner = it }, label = { Text("Max Sat") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(dtInner, { dtInner = it }, label = { Text("Ts (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
            }

            HorizontalDivider()

            // 5. BUTTERWORTH LOW-PASS FILTER (AT INNER PID OUTPUT -> RATE COMMAND)
            Text("Butterworth LPF (Inner PID Output)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(
                text = String.format(
                    Locale.US,
                    "fs = %.1f Hz | Valid Cutoff (fc): 0.1 – %.1f Hz",
                    previewFsHz,
                    (previewNyquistHz - 0.1).coerceAtLeast(0.1)
                ),
                fontSize = 11.sp,
                color = Color.Gray
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = filterCutoffHz,
                    onValueChange = { filterCutoffHz = it },
                    label = { Text("Cutoff (Hz)") },
                    modifier = Modifier.weight(1.2f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = filterOrder,
                    onValueChange = { filterOrder = it },
                    label = { Text("Order") },
                    modifier = Modifier.weight(0.8f),
                    singleLine = true
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableFilter, onCheckedChange = { enableFilter = it })
                    Text("LPF", fontSize = 13.sp)
                }
            }

            HorizontalDivider()

            // 6. OUTER PID (ANGULAR RATE -> TORQUE LOOP)
            Text("Outer PID (Angular Rate -> Torque)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(kpOuter, { kpOuter = it }, label = { Text("Kp Rate") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(kiOuter, { kiOuter = it }, label = { Text("Ki Rate") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(kdOuter, { kdOuter = it }, label = { Text("Kd Rate") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(minSatOuter, { minSatOuter = it }, label = { Text("Min Torque") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(maxSatOuter, { maxSatOuter = it }, label = { Text("Max Torque") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(dtOuter, { dtOuter = it }, label = { Text("Ts (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
            }

            // 7. ENABLE CHECKBOXES & APPLY BUTTON
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableInner, onCheckedChange = { enableInner = it })
                    Text("Inner PID", fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enableOuter, onCheckedChange = { enableOuter = it })
                    Text("Outer PID", fontSize = 13.sp)
                }
                Button(onClick = {
                    axis.desiredAngle = desiredAngle.toDoubleOrNull() ?: 0.0
                    axis.anglePID.kp = kpInner.toDoubleOrNull() ?: 0.0
                    axis.anglePID.ki = kiInner.toDoubleOrNull() ?: 0.0
                    axis.anglePID.kd = kdInner.toDoubleOrNull() ?: 0.0
                    axis.anglePID.setSaturationLimits(
                        minSatInner.toDoubleOrNull() ?: -250.0,
                        maxSatInner.toDoubleOrNull() ?: 250.0
                    )
                    axis.sampleTimeAngleMs = (dtInner.toLongOrNull() ?: 10L).coerceAtLeast(1L)

                    val requestedCutoff = filterCutoffHz.toDoubleOrNull() ?: 15.0
                    val requestedOrder = filterOrder.toIntOrNull() ?: 2
                    val appliedCutoff = axis.configureInnerOutputFilter(
                        cutoffHz = requestedCutoff,
                        order = requestedOrder,
                        enabled = enableFilter
                    )
                    filterCutoffHz = String.format(Locale.US, "%.2f", appliedCutoff)
                    filterOrder = axis.innerFilterOrder.toString()

                    if (enableInner) axis.enableAngle = true else axis.stopAngle()

                    axis.ratePID.kp = kpOuter.toDoubleOrNull() ?: 0.0
                    axis.ratePID.ki = kiOuter.toDoubleOrNull() ?: 0.0
                    axis.ratePID.kd = kdOuter.toDoubleOrNull() ?: 0.0
                    axis.ratePID.setSaturationLimits(
                        minSatOuter.toDoubleOrNull() ?: -1000.0,
                        maxSatOuter.toDoubleOrNull() ?: 1000.0
                    )
                    axis.sampleTimeRateMs = (dtOuter.toLongOrNull() ?: 10L).coerceAtLeast(1L)
                    if (enableOuter) axis.enableRate = true else axis.stopRate()
                }) {
                    Text("Apply ${axis.axisName}")
                }
            }

            HorizontalDivider()

            // 8. DEDICATED BOX BELOW THE PID WINDOW FOR FINAL APPLIED OUTPUT TORQUE
            TelemetryWindow(
                label = "FINAL APPLIED OUTPUT TORQUE (${axis.axisName})",
                value = String.format(Locale.US, "%.2f", telemetry.torqueOutput),
                subLabel = String.format(Locale.US, "Rate Error: %.2f °/s", telemetry.rateError),
                valueColor = Color(0xFF40C4FF),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun TelemetryWindow(
    label: String,
    value: String,
    subLabel: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color(0xFF00E676)
) {
    Column(
        modifier = modifier
            .background(Color(0xFF1E1E1E), RoundedCornerShape(8.dp))
            .border(1.dp, Color(0xFF424242), RoundedCornerShape(8.dp))
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = Color(0xFF90CAF9), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(4.dp))
        Text(value, color = valueColor, fontSize = 20.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(2.dp))
        Text(subLabel, color = Color(0xFFBDBDBD), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}
