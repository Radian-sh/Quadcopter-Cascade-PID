package com.banumusateam.digitalpid

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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

data class AngularRateSample(
    val pitchRate: Double,
    val rollRate: Double,
    val yawRate: Double
)

class RateTelemetryServer(
    private val context: Context,
    private val rateProvider: () -> AngularRateSample
) {
    companion object {
        const val DEFAULT_PORT = 8080
        const val DEFAULT_SAMPLE_TIME_MS = 100L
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

    // Hotspot management (Android 8.0+ LocalOnlyHotspot)
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    private val _isServerRunning = MutableStateFlow(false)
    val isServerRunning: StateFlow<Boolean> = _isServerRunning

    private val _serverStatus = MutableStateFlow("Server OFF")
    val serverStatus: StateFlow<String> = _serverStatus

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl

    private val _isHotspotOn = MutableStateFlow(false)
    val isHotspotOn: StateFlow<Boolean> = _isHotspotOn

    private val _hotspotStatus = MutableStateFlow("Hotspot OFF")
    val hotspotStatus: StateFlow<String> = _hotspotStatus

    private val _detectedIp = MutableStateFlow(detectLocalIpAddress())
    val detectedIp: StateFlow<String> = _detectedIp

    // =========================================================================
    // 1. HOTSPOT CONTROL (ON / OFF)
    // =========================================================================

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun startHotspot() {
        if (_isHotspotOn.value) return
        val wm = wifiManager
        if (wm == null) {
            _hotspotStatus.value = "Wi-Fi hardware unavailable"
            return
        }

        _hotspotStatus.value = "Starting Hotspot..."
        try {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        super.onStarted(reservation)
                        hotspotReservation = reservation
                        _isHotspotOn.value = true

                        val ssid: String
                        val password: String
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val cfg = reservation.softApConfiguration
                            ssid = cfg.ssid ?: "AndroidHotspot"
                            password = cfg.passphrase ?: "(none)"
                        } else {
                            val cfg = reservation.wifiConfiguration
                            ssid = cfg?.SSID ?: "AndroidHotspot"
                            password = cfg?.preSharedKey ?: "(none)"
                        }

                        _hotspotStatus.value = "Hotspot ON | SSID: $ssid | Pass: $password"

                        // Wait briefly for the hotspot network interface IP to come up
                        serverScope.launch {
                            delay(800L)
                            val newIp = detectLocalIpAddress()
                            _detectedIp.value = newIp
                            if (_isServerRunning.value) {
                                _serverUrl.value = "http://$newIp:$DEFAULT_PORT"
                            }
                        }
                    }

                    override fun onStopped() {
                        super.onStopped()
                        hotspotReservation = null
                        _isHotspotOn.value = false
                        _hotspotStatus.value = "Hotspot Stopped"
                    }

                    override fun onFailed(reason: Int) {
                        super.onFailed(reason)
                        hotspotReservation = null
                        _isHotspotOn.value = false
                        val reasonText = when (reason) {
                            ERROR_NO_CHANNEL -> "No Wi-Fi channel available"
                            ERROR_GENERIC -> "Enable Location / Turn off active Wi-Fi tethering"
                            ERROR_INCOMPATIBLE_MODE -> "Turn off existing system Hotspot first"
                            ERROR_TETHERING_DISALLOWED -> "Hotspot disallowed by device policy"
                            else -> "Error code $reason"
                        }
                        _hotspotStatus.value = "Hotspot Failed: $reasonText"
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (se: SecurityException) {
            _isHotspotOn.value = false
            _hotspotStatus.value = "Hotspot Permission Denied"
        } catch (e: Exception) {
            _isHotspotOn.value = false
            _hotspotStatus.value = "Hotspot Error: ${e.message}"
        }
    }

    fun stopHotspot() {
        try {
            hotspotReservation?.close()
        } catch (ignored: Exception) {}
        hotspotReservation = null
        _isHotspotOn.value = false
        _hotspotStatus.value = "Hotspot OFF"
    }

    // =========================================================================
    // 2. WEB SERVER CONTROL (ON / OFF) & LIVE STREAMING
    // =========================================================================

    fun updateSampleTime(newSampleTimeMs: Long) {
        sampleTimeMs = newSampleTimeMs.coerceIn(10L, 5000L)
    }

    fun toggleServer(ipAddress: String, requestedSampleTimeMs: Long, port: Int = DEFAULT_PORT) {
        if (_isServerRunning.value) {
            stopServer()
        } else {
            startServer(ipAddress, requestedSampleTimeMs, port)
        }
    }

    fun startServer(ipAddress: String, requestedSampleTimeMs: Long, port: Int = DEFAULT_PORT) {
        if (_isServerRunning.value) return
        updateSampleTime(requestedSampleTimeMs)

        val cleanIp = ipAddress.trim().ifEmpty { "0.0.0.0" }

        serverScope.launch {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true

                var boundDisplayIp = cleanIp
                try {
                    val bindAddr = InetAddress.getByName(cleanIp)
                    socket.bind(InetSocketAddress(bindAddr, port))
                } catch (bindEx: Exception) {
                    // Fallback to 0.0.0.0 if the typed IP is not currently assigned to a phone interface
                    socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
                    boundDisplayIp = detectLocalIpAddress()
                }

                if (boundDisplayIp == "0.0.0.0") {
                    boundDisplayIp = detectLocalIpAddress()
                }

                serverSocket = socket
                _isServerRunning.value = true
                _serverUrl.value = "http://$boundDisplayIp:$port"
                _serverStatus.value = "Server ON (dt = ${sampleTimeMs} ms)"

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
        stopHotspot()
        serverScope.cancel()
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

            // Drain remaining HTTP request headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val path = requestLine.split(" ").getOrNull(1)?.substringBefore("?") ?: "/"
            val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))

            when (path) {
                "/stream" -> {
                    client.soTimeout = 0 // Keep SSE connection open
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

                "/api/rates" -> {
                    val s = rateProvider()
                    val json = String.format(
                        Locale.US,
                        "{\"pitch\":%.3f,\"roll\":%.3f,\"yaw\":%.3f,\"dt\":%d}",
                        s.pitchRate, s.rollRate, s.yawRate, sampleTimeMs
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

    private fun startBroadcastLoop() {
        streamJob?.cancel()
        streamJob = serverScope.launch {
            val startTimeMs = System.currentTimeMillis()
            while (isActive && _isServerRunning.value) {
                val loopStart = System.currentTimeMillis()
                val elapsedSec = (loopStart - startTimeMs) / 1000.0
                val dt = sampleTimeMs

                if (sseClients.isNotEmpty()) {
                    val sample = rateProvider()
                    val payload = String.format(
                        Locale.US,
                        "data: {\"t\":%.2f,\"pitch\":%.3f,\"roll\":%.3f,\"yaw\":%.3f,\"dt\":%d}\n\n",
                        elapsedSec,
                        sample.pitchRate,
                        sample.rollRate,
                        sample.yawRate,
                        dt
                    )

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

                val elapsed = System.currentTimeMillis() - loopStart
                val sleepMs = (dt - elapsed).coerceAtLeast(1L)
                delay(sleepMs)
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
                        // Prefer Android Hotspot / Wi-Fi interfaces (ap0, wlan0, swlan0)
                        if (ni.name.startsWith("ap") || ni.name.startsWith("wlan") || ni.name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallbackIp == null) fallbackIp = ip
                    }
                }
            }
            if (fallbackIp != null) return fallbackIp
        } catch (ignored: Exception) {}
        return "0.0.0.0"
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (ignored: IOException) {}
    }

    // =========================================================================
    // 3. EMBEDDED OFFLINE HTML + JAVASCRIPT REAL-TIME 3-AXIS PLOTTER
    // =========================================================================

    private fun buildDashboardHtml(): String {
        val initialDt = sampleTimeMs
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Quadcopter Angular Rate Live Plots</title>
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
    gap: 16px;
  }
  .card {
    background: #1e293b;
    border: 1px solid #334155;
    border-radius: 10px;
    padding: 14px;
  }
  .card-head {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    margin-bottom: 10px;
  }
  .card-title { font-size: 15px; font-weight: 700; }
  .live-val { font-size: 20px; font-weight: 700; }
  canvas {
    width: 100%;
    height: 220px;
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
    <h1>Quadcopter Angular Speed Telemetry (Pitch, Roll, Yaw)</h1>
    <div class="meta">
      <span id="dot" class="status-dot"></span>
      <span id="statusText">Connecting to stream...</span> |
      Step: <strong id="stepLabel">$initialDt ms</strong>
    </div>
  </div>
  <div class="controls">
    <button id="pauseBtn" onclick="togglePause()">Pause</button>
    <button class="secondary" onclick="clearPlots()">Clear</button>
  </div>
</header>

<div class="grid">
  <div class="card">
    <div class="card-head">
      <span class="card-title" style="color:#38bdf8;">PITCH ANGULAR SPEED (deg/s vs Time)</span>
      <span id="pitchVal" class="live-val" style="color:#38bdf8;">0.00 deg/s</span>
    </div>
    <canvas id="pitchCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <span class="card-title" style="color:#4ade80;">ROLL ANGULAR SPEED (deg/s vs Time)</span>
      <span id="rollVal" class="live-val" style="color:#4ade80;">0.00 deg/s</span>
    </div>
    <canvas id="rollCanvas"></canvas>
  </div>

  <div class="card">
    <div class="card-head">
      <span class="card-title" style="color:#fbbf24;">YAW ANGULAR SPEED (deg/s vs Time)</span>
      <span id="yawVal" class="live-val" style="color:#fbbf24;">0.00 deg/s</span>
    </div>
    <canvas id="yawCanvas"></canvas>
  </div>
</div>

<script>
  var MAX_POINTS = 150; // 15 seconds of history at 100 ms step
  var paused = false;
  var times = [];
  var pitchData = [];
  var rollData = [];
  var yawData = [];

  var latestSample = { t: 0, pitch: 0, roll: 0, yaw: 0, dt: $initialDt };
  var stepMs = $initialDt;
  var plotTimer = null;

  var pitchCanvas = document.getElementById('pitchCanvas');
  var rollCanvas = document.getElementById('rollCanvas');
  var yawCanvas = document.getElementById('yawCanvas');

  function togglePause() {
    paused = !paused;
    document.getElementById('pauseBtn').textContent = paused ? 'Resume' : 'Pause';
  }

  function clearPlots() {
    times = [];
    pitchData = [];
    rollData = [];
    yawData = [];
    renderAll();
  }

  function drawPlot(canvas, data, color) {
    var dpr = window.devicePixelRatio || 1;
    var rect = canvas.getBoundingClientRect();
    var w = Math.max(300, Math.floor(rect.width));
    var h = Math.max(180, Math.floor(rect.height));
    if (canvas.width !== w * dpr || canvas.height !== h * dpr) {
      canvas.width = w * dpr;
      canvas.height = h * dpr;
    }

    var ctx = canvas.getContext('2d');
    ctx.save();
    ctx.scale(dpr, dpr);
    ctx.clearRect(0, 0, w, h);

    var padL = 56, padR = 14, padT = 14, padB = 28;
    var plotW = w - padL - padR;
    var plotH = h - padT - padB;

    // Determine symmetric Y-axis bounds (minimum +/- 30 deg/s)
    var maxAbs = 30.0;
    for (var i = 0; i < data.length; i++) {
      var a = Math.abs(data[i]);
      if (a > maxAbs) maxAbs = a;
    }
    maxAbs = Math.ceil(maxAbs / 10.0) * 10.0;
    var minY = -maxAbs;
    var maxY = maxAbs;

    // Horizontal grid lines & Y labels
    ctx.strokeStyle = '#1e293b';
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

      ctx.fillText(yVal.toFixed(0), padL - 8, yPos);
    }

    // X-axis time labels
    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    if (times.length > 1) {
      var tFirst = times[0];
      var tLast = times[times.length - 1];
      for (var k = 0; k <= 4; k++) {
        var xf = k / 4;
        var xPos = padL + xf * plotW;
        var tLabel = (tFirst + xf * (tLast - tFirst)).toFixed(1) + 's';
        ctx.fillText(tLabel, xPos, padT + plotH + 8);
      }
    } else {
      ctx.fillText('Time (s)', padL + plotW / 2, padT + plotH + 8);
    }

    // Plot waveform
    if (data.length > 1) {
      ctx.beginPath();
      ctx.strokeStyle = color;
      ctx.lineWidth = 2;
      for (var j = 0; j < data.length; j++) {
        var x = padL + (j / (MAX_POINTS - 1)) * plotW;
        var normY = (data[j] - minY) / (maxY - minY);
        var y = padT + (1 - normY) * plotH;
        if (j === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      }
      ctx.stroke();
    }

    ctx.restore();
  }

  function renderAll() {
    drawPlot(pitchCanvas, pitchData, '#38bdf8');
    drawPlot(rollCanvas, rollData, '#4ade80');
    drawPlot(yawCanvas, yawData, '#fbbf24');
  }

  function pushPoint(sample) {
    if (paused) return;
    times.push(sample.t);
    pitchData.push(sample.pitch);
    rollData.push(sample.roll);
    yawData.push(sample.yaw);

    if (times.length > MAX_POINTS) {
      times.shift();
      pitchData.shift();
      rollData.shift();
      yawData.shift();
    }

    document.getElementById('pitchVal').textContent = sample.pitch.toFixed(2) + ' deg/s';
    document.getElementById('rollVal').textContent = sample.roll.toFixed(2) + ' deg/s';
    document.getElementById('yawVal').textContent = sample.yaw.toFixed(2) + ' deg/s';
    renderAll();
  }

  // Fixed 100 ms (or configured server dt) plot stepping timer
  function resetPlotTimer(intervalMs) {
    if (plotTimer) clearInterval(plotTimer);
    stepMs = Math.max(20, intervalMs || 100);
    document.getElementById('stepLabel').textContent = stepMs + ' ms';
    plotTimer = setInterval(function() {
      if (sseConnected) {
        pushPoint(latestSample);
      }
    }, stepMs);
  }

  var sseConnected = false;
  function connectStream() {
    var evtSource = new EventSource('/stream');
    evtSource.onopen = function() {
      sseConnected = true;
      document.getElementById('dot').classList.add('connected');
      document.getElementById('statusText').textContent = 'Streaming Live';
    };
    evtSource.onmessage = function(e) {
      try {
        var obj = JSON.parse(e.data);
        latestSample = obj;
        if (obj.dt && obj.dt !== stepMs) {
          resetPlotTimer(obj.dt);
        }
      } catch (err) {}
    };
    evtSource.onerror = function() {
      sseConnected = false;
      document.getElementById('dot').classList.remove('connected');
      document.getElementById('statusText').textContent = 'Reconnecting...';
    };
  }

  window.addEventListener('resize', renderAll);
  resetPlotTimer(stepMs);
  connectStream();
  renderAll();
</script>
</body>
</html>
        """.trimIndent()
    }
}
