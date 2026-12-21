package com.banumusateam.digitalpid

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class TelemetryStreamSnapshot(
    val pitchRate: Double,
    val rollRate: Double,
    val yawRate: Double,
    val pitchTorque: Double,
    val rollTorque: Double,
    val yawTorque: Double,
    val pitchSampleTimeMs: Long,
    val rollSampleTimeMs: Long,
    val yawSampleTimeMs: Long
)

class RateTelemetryServer(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val telemetryProvider: () -> TelemetryStreamSnapshot
) {
    companion object {
        const val DEFAULT_PORT = 8080
        const val MIN_PORT = 1000
        const val MAX_PORT = 9999
        const val DEFAULT_SAMPLE_TIME_MS = 100L
        private const val NO_NETWORK_LABEL = "No Network"
    }

    private data class SseClient(
        val socket: Socket,
        val writer: BufferedWriter
    )

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var streamJob: Job? = null
    private val sseClients = CopyOnWriteArrayList<SseClient>()

    @Volatile
    private var sampleTimeMs: Long = DEFAULT_SAMPLE_TIME_MS

    @Volatile
    private var activePort: Int = DEFAULT_PORT

    private val _isServerRunning = MutableStateFlow(false)
    val isServerRunning: StateFlow<Boolean> = _isServerRunning

    private val _serverStatus = MutableStateFlow("Server OFF")
    val serverStatus: StateFlow<String> = _serverStatus

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl

    private val _detectedIp = MutableStateFlow(detectLocalIpAddress())
    val detectedIp: StateFlow<String> = _detectedIp

    fun refreshIpAddress() {
        val currentIp = detectLocalIpAddress()
        _detectedIp.value = currentIp
        if (_isServerRunning.value) {
            _serverUrl.value = formatServerUrl(currentIp, activePort)
        }
    }

    fun updateSampleTime(newSampleTimeMs: Long) {
        sampleTimeMs = newSampleTimeMs.coerceIn(10L, 5000L)
        if (_isServerRunning.value) {
            _serverStatus.value = "Server ON (Port $activePort | Rate dt = ${sampleTimeMs} ms)"
        }
    }

    fun toggleServer(requestedPort: Int, requestedSampleTimeMs: Long) {
        if (_isServerRunning.value) {
            stopServer()
        } else {
            startServer(requestedPort, requestedSampleTimeMs)
        }
    }

    fun startServer(requestedPort: Int, requestedSampleTimeMs: Long) {
        if (_isServerRunning.value) return

        val safePort = if (requestedPort in MIN_PORT..MAX_PORT) requestedPort else DEFAULT_PORT
        activePort = safePort
        sampleTimeMs = requestedSampleTimeMs.coerceIn(10L, 5000L)

        serverScope.launch {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), safePort))

                val currentIp = detectLocalIpAddress()
                _detectedIp.value = currentIp

                serverSocket = socket
                _isServerRunning.value = true
                _serverUrl.value = formatServerUrl(currentIp, safePort)
                _serverStatus.value = "Server ON (Port $safePort | Rate dt = ${sampleTimeMs} ms)"

                startAcceptLoop(socket)
                startBroadcastLoop()
            } catch (e: Exception) {
                _isServerRunning.value = false
                _serverUrl.value = ""
                _serverStatus.value = "Server Start Error: ${e.message}"
            }
        }
    }

    fun stopServer() {
        _isServerRunning.value = false
        acceptJob?.cancel()
        streamJob?.cancel()
        acceptJob = null
        streamJob = null

        for (client in sseClients) {
            closeQuietly(client.socket)
        }
        sseClients.clear()

        try {
            serverSocket?.close()
        } catch (ignored: IOException) {}
        serverSocket = null

        _serverUrl.value = ""
        _serverStatus.value = "Server OFF"
    }

    fun cleanup() {
        stopServer()
        serverScope.cancel()
    }

    private fun formatServerUrl(ip: String, port: Int): String {
        return if (ip == NO_NETWORK_LABEL) {
            "Connect to Wi-Fi or Hotspot (Port $port)"
        } else {
            "http://$ip:$port"
        }
    }

    private fun startAcceptLoop(socket: ServerSocket) {
        acceptJob?.cancel()
        acceptJob = serverScope.launch {
            while (isActive && _isServerRunning.value && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (e: IOException) {
                    if (_isServerRunning.value) {
                        _serverStatus.value = "Server Stopped"
                    }
                    break
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val requestLine = reader.readLine() ?: run {
                closeQuietly(client)
                return
            }

            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val path = requestLine.split(" ").getOrNull(1)?.substringBefore("?") ?: "/"
            val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))

            when (path) {
                "/stream" -> {
                    client.soTimeout = 0
                    writer.write(
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: keep-alive\r\n" +
                            "Access-Control-Allow-Origin: *\r\n\r\n"
                    )
                    writer.flush()
                    sseClients.add(SseClient(client, writer))
                }

                "/api/rates", "/api/telemetry" -> {
                    val s = telemetryProvider()
                    val json = String.format(
                        Locale.US,
                        "{\"pitchRate\":%.3f,\"rollRate\":%.3f,\"yawRate\":%.3f,\"rateDt\":%d," +
                            "\"pitchTorque\":%.3f,\"rollTorque\":%.3f,\"yawTorque\":%.3f," +
                            "\"pitchTs\":%d,\"rollTs\":%d,\"yawTs\":%d}",
                        s.pitchRate, s.rollRate, s.yawRate, sampleTimeMs,
                        s.pitchTorque, s.rollTorque, s.yawTorque,
                        s.pitchSampleTimeMs, s.rollSampleTimeMs, s.yawSampleTimeMs
                    )
                    sendHttpResponse(writer, "application/json; charset=utf-8", json)
                    closeQuietly(client)
                }

                else -> {
                    sendHttpResponse(writer, "text/html; charset=utf-8", buildDashboardHtml())
                    closeQuietly(client)
                }
            }
        } catch (e: Exception) {
            closeQuietly(client)
        }
    }

    private fun sendHttpResponse(writer: BufferedWriter, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        writer.write(
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        )
        writer.write(body)
        writer.flush()
    }

    /**
     * Multi-rate SSE streamer:
     *  - Angular speeds (Pitch, Roll, Yaw) stream at the server's configured sampleTimeMs (default 100 ms).
     *  - Final applied output torques stream independently at each section's PID sampling time (Ts ms).
     */
    private fun startBroadcastLoop() {
        streamJob?.cancel()
        streamJob = serverScope.launch {
            val startNs = System.nanoTime()
            var lastRateTickMs = 0L
            var lastPitchTorqueTickMs = 0L
            var lastRollTorqueTickMs = 0L
            var lastYawTorqueTickMs = 0L

            while (isActive && _isServerRunning.value) {
                if (sseClients.isNotEmpty()) {
                    val nowMs = System.currentTimeMillis()
                    val snapshot = telemetryProvider()

                    val rateDt = sampleTimeMs.coerceAtLeast(10L)
                    val pitchTs = snapshot.pitchSampleTimeMs.coerceAtLeast(1L)
                    val rollTs = snapshot.rollSampleTimeMs.coerceAtLeast(1L)
                    val yawTs = snapshot.yawSampleTimeMs.coerceAtLeast(1L)

                    val sendRates = (nowMs - lastRateTickMs) >= rateDt
                    val sendPitchTorque = (nowMs - lastPitchTorqueTickMs) >= pitchTs
                    val sendRollTorque = (nowMs - lastRollTorqueTickMs) >= rollTs
                    val sendYawTorque = (nowMs - lastYawTorqueTickMs) >= yawTs

                    if (sendRates || sendPitchTorque || sendRollTorque || sendYawTorque) {
                        val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
                        val sb = StringBuilder(192)
                        sb.append("data: {\"t\":")
                        sb.append(String.format(Locale.US, "%.3f", elapsedSec))

                        if (sendRates) {
                            lastRateTickMs = nowMs
                            sb.append(
                                String.format(
                                    Locale.US,
                                    ",\"r\":{\"p\":%.3f,\"r\":%.3f,\"y\":%.3f,\"dt\":%d}",
                                    snapshot.pitchRate,
                                    snapshot.rollRate,
                                    snapshot.yawRate,
                                    rateDt
                                )
                            )
                        }

                        if (sendPitchTorque) {
                            lastPitchTorqueTickMs = nowMs
                            sb.append(
                                String.format(
                                    Locale.US,
                                    ",\"tp\":{\"v\":%.3f,\"ts\":%d}",
                                    snapshot.pitchTorque,
                                    pitchTs
                                )
                            )
                        }

                        if (sendRollTorque) {
                            lastRollTorqueTickMs = nowMs
                            sb.append(
                                String.format(
                                    Locale.US,
                                    ",\"tr\":{\"v\":%.3f,\"ts\":%d}",
                                    snapshot.rollTorque,
                                    rollTs
                                )
                            )
                        }

                        if (sendYawTorque) {
                            lastYawTorqueTickMs = nowMs
                            sb.append(
                                String.format(
                                    Locale.US,
                                    ",\"ty\":{\"v\":%.3f,\"ts\":%d}",
                                    snapshot.yawTorque,
                                    yawTs
                                )
                            )
                        }

                        sb.append("}\n\n")
                        val payload = sb.toString()

                        val deadClients = mutableListOf<SseClient>()
                        for (client in sseClients) {
                            try {
                                synchronized(client.writer) {
                                    client.writer.write(payload)
                                    client.writer.flush()
                                }
                            } catch (e: IOException) {
                                deadClients.add(client)
                            }
                        }

                        for (dead in deadClients) {
                            sseClients.remove(dead)
                            closeQuietly(dead.socket)
                        }
                    }
                }

                delay(1L) // 1 ms tick resolution to honor per-axis PID sampling times
            }
        }
    }

    fun detectLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            var fallbackIp: String? = null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ni.name.startsWith("ap") || ni.name.startsWith("wlan") || ni.name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallbackIp == null) fallbackIp = ip
                    }
                }
            }
            if (fallbackIp != null) return fallbackIp
        } catch (ignored: Exception) {}
        return NO_NETWORK_LABEL
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (ignored: IOException) {}
    }

    // =========================================================================
    // EMBEDDED OFFLINE HTML + JAVASCRIPT REAL-TIME 6-PLOT DASHBOARD
    // (3 Angular Speeds + 3 Final Applied Output Torques)
    // =========================================================================

    private fun buildDashboardHtml(): String {
        val snap = telemetryProvider()
        val initialRateDt = sampleTimeMs
        val initialPitchTs = snap.pitchSampleTimeMs
        val initialRollTs = snap.rollSampleTimeMs
        val initialYawTs = snap.yawSampleTimeMs

        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Quadcopter Rates & Output Torques</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    background: #0f172a;
    color: #e2e8f0;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, monospace;
    padding: 16px;
  }
  header {
    display: flex;
    flex-wrap: wrap;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
    background: #1e293b;
    padding: 14px 18px;
    border-radius: 10px;
    border: 1px solid #334155;
    margin-bottom: 16px;
  }
  h1 { font-size: 18px; color: #38bdf8; }
  .meta { font-size: 13px; color: #94a3b8; margin-top: 4px; }
  .section-heading {
    font-size: 14px;
    font-weight: 700;
    letter-spacing: 0.6px;
    color: #cbd5e1;
    margin: 18px 0 10px 2px;
    padding-left: 10px;
    border-left: 4px solid #38bdf8;
  }
  .section-heading.torque {
    border-left-color: #f472b6;
  }
  .controls { display: flex; gap: 8px; align-items: center; }
  button {
    background: #2563eb;
    color: #fff;
    border: none;
    padding: 8px 14px;
    border-radius: 6px;
    cursor: pointer;
    font-weight: 600;
    font-size: 13px;
  }
  button.secondary { background: #475569; }
  button:hover { opacity: 0.9; }
  .status-dot {
    display: inline-block;
    width: 10px;
    height: 10px;
    border-radius: 50%;
    background: #ef4444;
    margin-right: 6px;
  }
  .status-dot.connected { background: #22c55e; }
  .grid {
    display: grid;
    grid-template-columns: 1fr;
    gap: 14px;
  }
  .card {
    background: #1e293b;
    border: 1px solid #334155;
    border-radius: 10px;
    padding: 14px;
  }
  .card-head {
    display: flex;
    flex-wrap: wrap;
    justify-content: space-between;
    align-items: baseline;
    gap: 8px;
    margin-bottom: 10px;
  }
  .card-title { font-size: 15px; font-weight: 700; }
  .ts-badge {
    font-size: 12px;
    color: #94a3b8;
    background: #0f172a;
    border: 1px solid #334155;
    padding: 2px 8px;
    border-radius: 999px;
    margin-left: 8px;
  }
  .live-val { font-size: 20px; font-weight: 700; }
  canvas {
    width: 100%;
    height: 200px;
    display: block;
    background: #0b1120;
    border-radius: 6px;
    border: 1px solid #334155;
  }
</style>
</head>
<body>
<header>
  <div>
    <h1>Quadcopter Telemetry: Angular Speeds & Final Applied Output Torques</h1>
    <div class="meta">
      <span id="dot" class="status-dot"></span>
      <span id="statusText">Connecting to stream...</span> |
      Rate Step: <strong id="rateStepLabel">$initialRateDt ms</strong>
    </div>
  </div>
  <div class="controls">
    <button id="pauseBtn" onclick="togglePause()">Pause</button>
    <button class="secondary" onclick="clearPlots()">Clear</button>
  </div>
</header>

<div class="section-heading">ANGULAR SPEEDS (deg/s vs Time)</div>
<div class="grid">
  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#38bdf8;">PITCH ANGULAR SPEED</span>
        <span id="pitchRateTs" class="ts-badge">dt: $initialRateDt ms</span>
      </div>
      <span id="pitchRateVal" class="live-val" style="color:#38bdf8;">0.00 deg/s</span>
    </div>
    <canvas id="pitchRateCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#4ade80;">ROLL ANGULAR SPEED</span>
        <span id="rollRateTs" class="ts-badge">dt: $initialRateDt ms</span>
      </div>
      <span id="rollRateVal" class="live-val" style="color:#4ade80;">0.00 deg/s</span>
    </div>
    <canvas id="rollRateCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#fbbf24;">YAW ANGULAR SPEED</span>
        <span id="yawRateTs" class="ts-badge">dt: $initialRateDt ms</span>
      </div>
      <span id="yawRateVal" class="live-val" style="color:#fbbf24;">0.00 deg/s</span>
    </div>
    <canvas id="yawRateCanvas"></canvas>
  </div>
</div>

<div class="section-heading torque">FINAL APPLIED OUTPUT TORQUES (PID Sampling Time vs Time)</div>
<div class="grid">
  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#f472b6;">PITCH FINAL APPLIED OUTPUT TORQUE</span>
        <span id="pitchTorqueTs" class="ts-badge">PID Ts: $initialPitchTs ms</span>
      </div>
      <span id="pitchTorqueVal" class="live-val" style="color:#f472b6;">0.00</span>
    </div>
    <canvas id="pitchTorqueCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#c084fc;">ROLL FINAL APPLIED OUTPUT TORQUE</span>
        <span id="rollTorqueTs" class="ts-badge">PID Ts: $initialRollTs ms</span>
      </div>
      <span id="rollTorqueVal" class="live-val" style="color:#c084fc;">0.00</span>
    </div>
    <canvas id="rollTorqueCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <div>
        <span class="card-title" style="color:#fb923c;">YAW FINAL APPLIED OUTPUT TORQUE</span>
        <span id="yawTorqueTs" class="ts-badge">PID Ts: $initialYawTs ms</span>
      </div>
      <span id="yawTorqueVal" class="live-val" style="color:#fb923c;">0.00</span>
    </div>
    <canvas id="yawTorqueCanvas"></canvas>
  </div>
</div>

<script>
  var RATE_WINDOW_SEC = 15.0;
  var TORQUE_WINDOW_SEC = 10.0;
  var MAX_RATE_POINTS = 600;
  var MAX_TORQUE_POINTS = 1200;

  var paused = false;
  var needsRender = false;

  // Angular Speed buffers
  var rateTimes = [];
  var pitchRateData = [];
  var rollRateData = [];
  var yawRateData = [];

  // Final Applied Output Torque buffers (independent per-axis PID sampling times)
  var pitchTorqueTimes = [], pitchTorqueData = [];
  var rollTorqueTimes = [], rollTorqueData = [];
  var yawTorqueTimes = [], yawTorqueData = [];

  var pitchRateCanvas = document.getElementById('pitchRateCanvas');
  var rollRateCanvas = document.getElementById('rollRateCanvas');
  var yawRateCanvas = document.getElementById('yawRateCanvas');
  var pitchTorqueCanvas = document.getElementById('pitchTorqueCanvas');
  var rollTorqueCanvas = document.getElementById('rollTorqueCanvas');
  var yawTorqueCanvas = document.getElementById('yawTorqueCanvas');

  function togglePause() {
    paused = !paused;
    document.getElementById('pauseBtn').textContent = paused ? 'Resume' : 'Pause';
  }

  function clearPlots() {
    rateTimes = []; pitchRateData = []; rollRateData = []; yawRateData = [];
    pitchTorqueTimes = []; pitchTorqueData = [];
    rollTorqueTimes = []; rollTorqueData = [];
    yawTorqueTimes = []; yawTorqueData = [];
    scheduleRender();
  }

  function pushTimeSeries(timeArr, valArr, t, v, windowSec, maxPoints) {
    timeArr.push(t);
    valArr.push(v);
    var minT = t - windowSec;
    while (timeArr.length > maxPoints || (timeArr.length > 2 && timeArr[0] < minT)) {
      timeArr.shift();
      valArr.shift();
    }
  }

  function drawPlot(canvas, timeArr, valArr, color, minHalfScale, windowSec) {
    var dpr = window.devicePixelRatio || 1;
    var rect = canvas.getBoundingClientRect();
    var w = Math.max(300, Math.floor(rect.width));
    var h = Math.max(170, Math.floor(rect.height));
    if (canvas.width !== w * dpr || canvas.height !== h * dpr) {
      canvas.width = w * dpr;
      canvas.height = h * dpr;
    }

    var ctx = canvas.getContext('2d');
    ctx.save();
    ctx.scale(dpr, dpr);
    ctx.clearRect(0, 0, w, h);

    var padL = 60, padR = 14, padT = 14, padB = 26;
    var plotW = w - padL - padR;
    var plotH = h - padT - padB;

    var maxAbs = minHalfScale;
    for (var i = 0; i < valArr.length; i++) {
      var a = Math.abs(valArr[i]);
      if (a > maxAbs) maxAbs = a;
    }
    var stepRound = maxAbs > 100 ? 50.0 : (maxAbs > 20 ? 10.0 : 2.0);
    maxAbs = Math.ceil(maxAbs / stepRound) * stepRound;
    var minY = -maxAbs;
    var maxY = maxAbs;

    ctx.fillStyle = '#94a3b8';
    ctx.font = '11px monospace';
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';

    var gridSteps = 4;
    for (var g = 0; g <= gridSteps; g++) {
      var frac = g / gridSteps;
      var yPos = padT + frac * plotH;
      var yVal = maxY - frac * (maxY - minY);

      ctx.beginPath();
      ctx.strokeStyle = (Math.abs(yVal) < 0.001) ? '#475569' : '#1e293b';
      ctx.lineWidth = (Math.abs(yVal) < 0.001) ? 1.5 : 1;
      ctx.moveTo(padL, yPos);
      ctx.lineTo(w - padR, yPos);
      ctx.stroke();

      ctx.fillText(maxAbs < 10 ? yVal.toFixed(1) : yVal.toFixed(0), padL - 8, yPos);
    }

    // Time window bounds for accurate timestamp plotting
    var tStart = 0.0;
    var tEnd = windowSec;
    if (timeArr.length > 0) {
      var lastT = timeArr[timeArr.length - 1];
      if (lastT > windowSec) {
        tEnd = lastT;
        tStart = lastT - windowSec;
      } else {
        tStart = timeArr[0];
        tEnd = tStart + windowSec;
      }
    }
    var tSpan = Math.max(0.1, tEnd - tStart);

    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    for (var k = 0; k <= 4; k++) {
      var xf = k / 4;
      var xPos = padL + xf * plotW;
      var tLabel = (tStart + xf * tSpan).toFixed(1) + 's';
      ctx.fillText(tLabel, xPos, padT + plotH + 7);
    }

    if (valArr.length > 1) {
      ctx.beginPath();
      ctx.strokeStyle = color;
      ctx.lineWidth = 2;
      for (var j = 0; j < valArr.length; j++) {
        var normX = (timeArr[j] - tStart) / tSpan;
        var x = padL + Math.max(0, Math.min(1, normX)) * plotW;
        var normY = (valArr[j] - minY) / (maxY - minY);
        var y = padT + (1 - normY) * plotH;
        if (j === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      }
      ctx.stroke();
    }

    ctx.restore();
  }

  function renderAll() {
    needsRender = false;
    drawPlot(pitchRateCanvas, rateTimes, pitchRateData, '#38bdf8', 30.0, RATE_WINDOW_SEC);
    drawPlot(rollRateCanvas, rateTimes, rollRateData, '#4ade80', 30.0, RATE_WINDOW_SEC);
    drawPlot(yawRateCanvas, rateTimes, yawRateData, '#fbbf24', 30.0, RATE_WINDOW_SEC);

    drawPlot(pitchTorqueCanvas, pitchTorqueTimes, pitchTorqueData, '#f472b6', 10.0, TORQUE_WINDOW_SEC);
    drawPlot(rollTorqueCanvas, rollTorqueTimes, rollTorqueData, '#c084fc', 10.0, TORQUE_WINDOW_SEC);
    drawPlot(yawTorqueCanvas, yawTorqueTimes, yawTorqueData, '#fb923c', 10.0, TORQUE_WINDOW_SEC);
  }

  function scheduleRender() {
    if (!needsRender) {
      needsRender = true;
      requestAnimationFrame(renderAll);
    }
  }

  function connectStream() {
    var evtSource = new EventSource('/stream');
    evtSource.onopen = function() {
      document.getElementById('dot').classList.add('connected');
      document.getElementById('statusText').textContent = 'Streaming Live';
    };
    evtSource.onmessage = function(e) {
      if (paused) return;
      try {
        var obj = JSON.parse(e.data);
        var t = obj.t;

        if (obj.r) {
          pushTimeSeries(rateTimes, pitchRateData, t, obj.r.p, RATE_WINDOW_SEC, MAX_RATE_POINTS);
          // Sync Roll and Yaw rate arrays to shared rateTimes length
          rollRateData.push(obj.r.r);
          yawRateData.push(obj.r.y);
          while (rollRateData.length > rateTimes.length) rollRateData.shift();
          while (yawRateData.length > rateTimes.length) yawRateData.shift();

          document.getElementById('pitchRateVal').textContent = obj.r.p.toFixed(2) + ' deg/s';
          document.getElementById('rollRateVal').textContent = obj.r.r.toFixed(2) + ' deg/s';
          document.getElementById('yawRateVal').textContent = obj.r.y.toFixed(2) + ' deg/s';
          var dtText = 'dt: ' + obj.r.dt + ' ms';
          document.getElementById('rateStepLabel').textContent = obj.r.dt + ' ms';
          document.getElementById('pitchRateTs').textContent = dtText;
          document.getElementById('rollRateTs').textContent = dtText;
          document.getElementById('yawRateTs').textContent = dtText;
        }

        if (obj.tp) {
          pushTimeSeries(pitchTorqueTimes, pitchTorqueData, t, obj.tp.v, TORQUE_WINDOW_SEC, MAX_TORQUE_POINTS);
          document.getElementById('pitchTorqueVal').textContent = obj.tp.v.toFixed(2);
          document.getElementById('pitchTorqueTs').textContent = 'PID Ts: ' + obj.tp.ts + ' ms';
        }

        if (obj.tr) {
          pushTimeSeries(rollTorqueTimes, rollTorqueData, t, obj.tr.v, TORQUE_WINDOW_SEC, MAX_TORQUE_POINTS);
          document.getElementById('rollTorqueVal').textContent = obj.tr.v.toFixed(2);
          document.getElementById('rollTorqueTs').textContent = 'PID Ts: ' + obj.tr.ts + ' ms';
        }

        if (obj.ty) {
          pushTimeSeries(yawTorqueTimes, yawTorqueData, t, obj.ty.v, TORQUE_WINDOW_SEC, MAX_TORQUE_POINTS);
          document.getElementById('yawTorqueVal').textContent = obj.ty.v.toFixed(2);
          document.getElementById('yawTorqueTs').textContent = 'PID Ts: ' + obj.ty.ts + ' ms';
        }

        scheduleRender();
      } catch (err) {}
    };
    evtSource.onerror = function() {
      document.getElementById('dot').classList.remove('connected');
      document.getElementById('statusText').textContent = 'Reconnecting...';
    };
  }

  window.addEventListener('resize', scheduleRender);
  connectStream();
  scheduleRender();
</script>
</body>
</html>
        """.trimIndent()
    }
}
