package com.banumusateam.digitalpid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.Locale

class UsbSerialController(private val context: Context) {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.banumusateam.digitalpid.USB_PERMISSION"
        private const val HANDSHAKE_PING_PACKET = "<PING>\n"
        private const val HANDSHAKE_ACK_TOKEN = "ACK"
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var serialPort: UsbSerialPort? = null
    private var pendingDevice: UsbDevice? = null

    private val writeLock = Any()
    private val usbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var readerJob: Job? = null
    private var handshakeJob: Job? = null

    // Initial state: Disconnected & Handshake OFF
    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus: StateFlow<String> = _connectionStatus

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _isHandshakeConnected = MutableStateFlow(false)
    val isHandshakeConnected: StateFlow<Boolean> = _isHandshakeConnected

    private var currentBaudRate: Int = 115200

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    synchronized(this) {
                        val device = pendingDevice
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                            (device != null && usbManager.hasPermission(device))

                        if (granted) {
                            openPort(currentBaudRate)
                        } else {
                            _connectionStatus.value = "USB Permission Denied by User"
                            _isConnected.value = false
                            _isHandshakeConnected.value = false
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    disconnect("USB Device Unplugged")
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // RECEIVER_EXPORTED is required on Android 13/14+ so Android system USB permission broadcasts arrive
        ContextCompat.registerReceiver(
            context,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    /**
     * Toggles the USB serial connection (Connect if disconnected, Disconnect if connected).
     */
    fun toggleConnection(baudRate: Int = 115200) {
        if (_isConnected.value) {
            disconnect("Disconnected")
        } else {
            connect(baudRate)
        }
    }

    fun connect(baudRate: Int = 115200) {
        currentBaudRate = baudRate
        try {
            val driver = findBestDriver()
            if (driver == null) {
                val rawDevices = usbManager.deviceList.values
                _connectionStatus.value = if (rawDevices.isEmpty()) {
                    "No USB device found (check OTG cable / phone OTG setting)"
                } else {
                    val d = rawDevices.first()
                    String.format(
                        Locale.US,
                        "Unsupported USB device (VID=0x%04X, PID=0x%04X)",
                        d.vendorId,
                        d.productId
                    )
                }
                _isConnected.value = false
                _isHandshakeConnected.value = false
                return
            }

            val device = driver.device
            pendingDevice = device

            // Always ask the user for Android USB permission if not already granted
            if (!usbManager.hasPermission(device)) {
                _connectionStatus.value = "Requesting USB Permission..."
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                // Explicit package is REQUIRED on Android 14+ (API 34) when using FLAG_MUTABLE
                val intent = Intent(ACTION_USB_PERMISSION).apply {
                    setPackage(context.packageName)
                }
                val permissionIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
                usbManager.requestPermission(device, permissionIntent)
                return
            }

            openPort(baudRate)
        } catch (e: Exception) {
            _connectionStatus.value = "USB Error: ${e.message}"
            disconnect("USB Error: ${e.message}")
        }
    }

    /**
     * Finds an Arduino UNO (R3/R4/CH340) or STM32 driver using default prober + custom fallback table.
     */
    private fun findBestDriver(): UsbSerialDriver? {
        val defaultDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (defaultDrivers.isNotEmpty()) return defaultDrivers[0]

        val customTable = ProbeTable().apply {
            // Arduino UNO R3 / R4 Minima / R4 WiFi
            addProduct(0x2341, 0x0043, CdcAcmSerialDriver::class.java)
            addProduct(0x2341, 0x0001, CdcAcmSerialDriver::class.java)
            addProduct(0x2A03, 0x0043, CdcAcmSerialDriver::class.java)
            addProduct(0x2341, 0x0069, CdcAcmSerialDriver::class.java)
            addProduct(0x2341, 0x1002, CdcAcmSerialDriver::class.java)
            // CH340 / CH341 Arduino UNO clones
            addProduct(0x1A86, 0x7523, Ch34xSerialDriver::class.java)
            addProduct(0x1A86, 0x7522, Ch34xSerialDriver::class.java)
            addProduct(0x1A86, 0x5523, Ch34xSerialDriver::class.java)
            // STM32 Native USB Virtual COM Port
            addProduct(0x0483, 0x5740, CdcAcmSerialDriver::class.java)
        }
        val customDrivers = UsbSerialProber(customTable).findAllDrivers(usbManager)
        return customDrivers.firstOrNull()
    }

    private fun openPort(baudRate: Int) {
        val driver = findBestDriver()
        if (driver == null) {
            _connectionStatus.value = "USB Device Lost"
            return
        }

        val connection = usbManager.openDevice(driver.device)
        if (connection == null) {
            _connectionStatus.value = "Failed to open USB Device"
            return
        }

        try {
            val port = driver.ports[0]
            port.open(connection)
            port.setParameters(baudRate, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.dtr = true
            port.rts = true

            serialPort = port
            _isConnected.value = true
            _isHandshakeConnected.value = false
            val deviceName = driver.device.productName ?: "Arduino/STM32"
            _connectionStatus.value = "Port Open ($deviceName @ $baudRate) — Waiting for Handshake..."

            startHandshakeAndReader(deviceName, baudRate)
        } catch (e: IOException) {
            disconnect("Open Error: ${e.message}")
        }
    }

    /**
     * Listens for "<ACK>" from Arduino/STM32 while periodically sending "<PING>\n"
     * until the handshake completes (handles Arduino UNO's ~2s auto-reset on serial open).
     */
    private fun startHandshakeAndReader(deviceName: String, baudRate: Int) {
        readerJob?.cancel()
        handshakeJob?.cancel()

        // 1. Reader coroutine: listens for hardware handshake reply ("ACK")
        readerJob = usbScope.launch {
            val buffer = ByteArray(128)
            val rxLine = StringBuilder()

            while (isActive && _isConnected.value) {
                val port = serialPort ?: break
                try {
                    val len = port.read(buffer, 200)
                    if (len > 0) {
                        val chunk = String(buffer, 0, len, Charsets.UTF_8)
                        rxLine.append(chunk)

                        if (rxLine.contains(HANDSHAKE_ACK_TOKEN, ignoreCase = true)) {
                            if (!_isHandshakeConnected.value) {
                                _isHandshakeConnected.value = true
                                _connectionStatus.value = "Handshake Connected: $deviceName @ $baudRate"
                            }
                            rxLine.clear()
                        } else if (rxLine.length > 256) {
                            rxLine.clear()
                        }
                    }
                } catch (e: IOException) {
                    disconnect("USB Read Lost")
                    break
                }
            }
        }

        // 2. Handshake pinger: sends "<PING>\n" every 500ms until hardware replies with ACK
        handshakeJob = usbScope.launch {
            while (isActive && _isConnected.value && !_isHandshakeConnected.value) {
                writeRaw(HANDSHAKE_PING_PACKET)
                delay(500L)
            }
        }
    }

    private fun writeRaw(text: String) {
        val port = serialPort ?: return
        if (!_isConnected.value) return
        synchronized(writeLock) {
            try {
                port.write(text.toByteArray(Charsets.UTF_8), 50)
            } catch (e: IOException) {
                disconnect("USB Write Lost")
            }
        }
    }

    /**
     * Sends the 3-element Torque array to Arduino/STM32 once the handshake is active:
     * torques[0] = Pitch Torque
     * torques[1] = Roll Torque
     * torques[2] = Yaw Torque
     */
    fun sendTorqueArray(torques: DoubleArray) {
        if (!_isConnected.value || !_isHandshakeConnected.value || torques.size < 3) return

        val packet = String.format(
            Locale.US,
            "<%.2f,%.2f,%.2f>\n",
            torques[0], // Pitch
            torques[1], // Roll
            torques[2]  // Yaw
        )
        writeRaw(packet)
    }

    fun disconnect(statusMessage: String = "Disconnected") {
        handshakeJob?.cancel()
        readerJob?.cancel()
        handshakeJob = null
        readerJob = null

        try {
            serialPort?.close()
        } catch (ignored: IOException) {}
        serialPort = null
        pendingDevice = null

        _isConnected.value = false
        _isHandshakeConnected.value = false
        _connectionStatus.value = statusMessage
    }

    fun unregister() {
        disconnect("Disconnected")
        try {
            context.unregisterReceiver(usbReceiver)
        } catch (ignored: Exception) {}
        usbScope.cancel()
    }
}
