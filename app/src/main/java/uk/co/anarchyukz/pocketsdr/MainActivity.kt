package uk.co.anarchyukz.pocketsdr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sdrtouch.core.SdrTcpArguments
import com.sdrtouch.core.devices.SdrDevice
import com.sdrtouch.rtlsdr.driver.RtlSdrDevice
import com.sdrtouch.rtlsdr.driver.RtlSdrDeviceProvider
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

private const val REALTEK_VENDOR_ID = 0x0BDA
private val RTL_SDR_PRODUCT_IDS = setOf(0x2832, 0x2838, 0x2831, 0x2833, 0x2837, 0x2848)
private const val RTL_TCP_PORT = 1234
private const val START_FREQUENCY_HZ = 100_000_000L

class MainActivity : ComponentActivity() {
    private lateinit var usbManager: UsbManager
    private var activeDriver: RtlSdrDevice? = null
    private var tcpSocket: Socket? = null
    private var streamThread: Thread? = null
    private var sessionId = 0
    private var usbStatus by mutableStateOf("Looking for RTL-SDR devices")
    private var deviceName by mutableStateOf("No SDR connected")
    private var iqBytes by mutableStateOf(0L)

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (device != null && isRtlSdr(device)) {
                    closeDevice()
                    usbStatus = "SDR disconnected"
                    deviceName = "No SDR connected"
                    iqBytes = 0L
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(USB_SERVICE) as UsbManager

        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }

        setContent {
            PocketSdrScreen(
                usbStatus = usbStatus,
                deviceName = deviceName,
                iqBytes = iqBytes,
                onRefresh = { refreshDevices() },
                onStop = { closeDevice() }
            )
        }
        refreshDevices()
    }

    private fun isRtlSdr(device: UsbDevice): Boolean =
        device.vendorId == REALTEK_VENDOR_ID && device.productId in RTL_SDR_PRODUCT_IDS

    private fun refreshDevices() {
        val rtl = usbManager.deviceList.values.firstOrNull { isRtlSdr(it) }
        if (rtl == null) {
            closeDevice()
            usbStatus = "No RTL-SDR detected"
            deviceName = "Connect your Nano 3 using USB-C OTG"
            return
        }

        deviceName = rtl.productName ?: "RTL-SDR compatible receiver"
        if (activeDriver != null) return
        startDriver(rtl)
    }

    private fun startDriver(device: UsbDevice) {
        closeDevice()
        usbStatus = "Loading native RTL-SDR driver…"
        iqBytes = 0L

        if (!RtlSdrDeviceProvider().loadNativeLibraries()) {
            usbStatus = "Could not load the native RTL-SDR driver"
            return
        }

        val thisSession = ++sessionId
        try {
            val driver = RtlSdrDevice(applicationContext, device)
            activeDriver = driver
            driver.addOnStatusListener(object : SdrDevice.OnStatusListener {
                override fun onOpen(sdrDevice: SdrDevice) {
                    runOnUiThread {
                        if (thisSession == sessionId) usbStatus = "RTL-SDR initialised — opening IQ stream…"
                    }
                    startIqStream(thisSession)
                }

                override fun onClosed(error: Throwable?) {
                    runOnUiThread {
                        if (thisSession == sessionId) {
                            usbStatus = if (error == null) "Receiver stopped" else
                                "Driver stopped: ${error.message ?: error.javaClass.simpleName}"
                            if (error != null) activeDriver = null
                        }
                    }
                }
            })

            val arguments = SdrTcpArguments.fromString(
                "-a 127.0.0.1 -p $RTL_TCP_PORT -f $START_FREQUENCY_HZ -s 2048000 -g 24"
            )
            usbStatus = "RTL-SDR detected — requesting USB access"
            driver.openAsync(arguments)
        } catch (error: Throwable) {
            activeDriver = null
            usbStatus = "Driver start failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun startIqStream(thisSession: Int) {
        val running = AtomicBoolean(true)
        streamThread = Thread({
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress("127.0.0.1", RTL_TCP_PORT), 7000)
                tcpSocket = socket
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val header = ByteArray(12)
                input.readFully(header)
                val magic = String(header, 0, 4, Charsets.US_ASCII)
                if (magic != "RTL0") throw IllegalStateException("Unexpected rtl_tcp handshake: $magic")

                runOnUiThread {
                    if (thisSession == sessionId) usbStatus = "Receiver streaming — tuned to 100.000 MHz"
                }

                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (running.get() && !socket.isClosed) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    runOnUiThread {
                        if (thisSession == sessionId) iqBytes = total
                    }
                }
                if (thisSession == sessionId) {
                    runOnUiThread { usbStatus = "IQ stream ended" }
                }
            } catch (error: Throwable) {
                if (thisSession == sessionId && activeDriver != null) {
                    runOnUiThread {
                        if (thisSession == sessionId) usbStatus =
                            "IQ connection failed: ${error.message ?: error.javaClass.simpleName}"
                    }
                }
            } finally {
                running.set(false)
            }
        }, "PocketSDR-IQ").apply { isDaemon = true; start() }
    }

    private fun closeDevice() {
        sessionId++
        try { tcpSocket?.close() } catch (_: Exception) {}
        tcpSocket = null
        streamThread = null
        activeDriver?.close()
        activeDriver = null
    }

    override fun onDestroy() {
        closeDevice()
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}

@Composable
private fun PocketSdrScreen(
    usbStatus: String,
    deviceName: String,
    iqBytes: Long,
    onRefresh: () -> Unit,
    onStop: () -> Unit
) {
    val bg = Color(0xFF090D14)
    val panel = Color(0xFF141C28)
    val cyan = Color(0xFF36D6D0)
    MaterialTheme(colorScheme = darkColorScheme(
        primary = cyan, background = bg, surface = panel,
        onBackground = Color(0xFFEAF1FA), onSurface = Color(0xFFEAF1FA)
    )) {
        Surface(Modifier.fillMaxSize(), color = bg) {
            Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("POCKETSDR", color = cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text("Radio spectrum explorer", fontSize = 23.sp, fontWeight = FontWeight.Bold)
                    }
                    Icon(Icons.Default.Usb, contentDescription = "USB", tint = cyan, modifier = Modifier.size(30.dp))
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("RECEIVER", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text(deviceName, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(usbStatus, color = Color(0xFFABB9C9), fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRefresh, modifier = Modifier.weight(1f)) { Text("Refresh") }
                            OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f)) { Text("Stop") }
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("SPECTRUM", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text(if (iqBytes > 0) "Live IQ data received" else "Waiting for IQ data", fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
                        SpectrumPlaceholder(Modifier.fillMaxWidth().height(170.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("100.000 MHz", color = Color.Gray, fontSize = 10.sp)
                            Text("${iqBytes / 1024} KiB received", color = cyan, fontSize = 10.sp)
                            Text("2.048 MS/s", color = Color.Gray, fontSize = 10.sp)
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("RECEIVER CONTROLS", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text("Native RTL-SDR driver, tuner setup and the rtl_tcp IQ connection are being brought online. Frequency and demodulation controls come next.", color = Color(0xFFABB9C9), fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("AM", "NFM", "WFM", "USB").forEach {
                                AssistChip(onClick = {}, label = { Text(it) }, enabled = false)
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("POCKETSDR  •  NATIVE RTL-SDR", color = Color(0xFF64748B), fontSize = 10.sp, letterSpacing = 1.sp)
            }
        }
    }
}

@Composable
private fun SpectrumPlaceholder(modifier: Modifier = Modifier) {
    Canvas(modifier.padding(vertical = 12.dp)) {
        val grid = Color(0xFF263747)
        for (i in 0..4) {
            val y = size.height * i / 4f
            drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f)
        }
        for (i in 0..8) {
            val x = size.width * i / 8f
            drawLine(grid, Offset(x, 0f), Offset(x, size.height), 1f)
        }
        val path = Path().apply {
            moveTo(0f, size.height * .78f)
            lineTo(size.width * .12f, size.height * .74f)
            lineTo(size.width * .2f, size.height * .76f)
            lineTo(size.width * .28f, size.height * .7f)
            lineTo(size.width * .34f, size.height * .73f)
            lineTo(size.width * .39f, size.height * .25f)
            lineTo(size.width * .42f, size.height * .72f)
            lineTo(size.width * .58f, size.height * .75f)
            lineTo(size.width * .67f, size.height * .68f)
            lineTo(size.width * .72f, size.height * .72f)
            lineTo(size.width * .78f, size.height * .12f)
            lineTo(size.width * .81f, size.height * .72f)
            lineTo(size.width, size.height * .76f)
        }
        drawPath(path, Color(0xFF36D6D0), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f))
    }
}
