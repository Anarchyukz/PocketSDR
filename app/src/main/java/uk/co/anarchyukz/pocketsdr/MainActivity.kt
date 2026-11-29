package uk.co.anarchyukz.pocketsdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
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

private const val ACTION_USB_PERMISSION = "uk.co.anarchyukz.pocketsdr.USB_PERMISSION"
private const val REALTEK_VENDOR_ID = 0x0BDA
private val RTL_SDR_PRODUCT_IDS = setOf(0x2832, 0x2838, 0x2831, 0x2833, 0x2837, 0x2848)

class MainActivity : ComponentActivity() {
    private lateinit var usbManager: UsbManager
    private var activeConnection: UsbDeviceConnection? = null
    private var activeInterface: UsbInterface? = null
    private var activeTransport: RtlUsbTransport? = null
    private var usbStatus by androidx.compose.runtime.mutableStateOf("Looking for RTL-SDR devices")
    private var deviceName by androidx.compose.runtime.mutableStateOf("No SDR connected")

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        openDevice(device)
                    } else {
                        usbStatus = "USB permission denied"
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (device != null && isRtlSdr(device)) {
                        closeDevice()
                        usbStatus = "SDR disconnected"
                        deviceName = "No SDR connected"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(USB_SERVICE) as UsbManager

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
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
                onRefresh = { refreshDevices() }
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
        if (usbManager.hasPermission(rtl)) {
            openDevice(rtl)
        } else {
            usbStatus = "RTL-SDR detected — requesting USB permission"
            val permissionIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(rtl, permissionIntent)
        }
    }

    private fun openDevice(device: UsbDevice) {
        closeDevice()
        if (device.interfaceCount == 0) {
            usbStatus = "Device has no USB interface"
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            usbStatus = "Android could not open the USB device"
            return
        }

        val usbInterface = device.getInterface(0)
        if (!connection.claimInterface(usbInterface, true)) {
            connection.close()
            usbStatus = "Could not claim RTL-SDR USB interface"
            return
        }

        if (connection.fileDescriptor < 0) {
            connection.releaseInterface(usbInterface)
            connection.close()
            usbStatus = "USB connection returned an invalid file descriptor"
            return
        }

        val transport = RtlUsbTransport(connection, usbInterface)
        if (!transport.hasBulkInput) {
            connection.releaseInterface(usbInterface)
            connection.close()
            usbStatus = "USB interface has no bulk input endpoint"
            return
        }

        activeConnection = connection
        activeInterface = usbInterface
        activeTransport = transport
        deviceName = device.productName ?: "RTL-SDR compatible receiver"
        usbStatus = "USB transport ready — RTL-SDR chipset initialisation is next"
    }

    private fun closeDevice() {
        activeTransport?.close()
        activeTransport = null
        activeConnection?.let { connection ->
            activeInterface?.let { usbInterface ->
                try { connection.releaseInterface(usbInterface) } catch (_: Exception) {}
            }
            connection.close()
        }
        activeConnection = null
        activeInterface = null
    }

    override fun onDestroy() {
        closeDevice()
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}

@Composable
private fun PocketSdrScreen(usbStatus: String, deviceName: String, onRefresh: () -> Unit) {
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
                        Button(onClick = onRefresh, modifier = Modifier.fillMaxWidth()) { Text("Refresh USB devices") }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("SPECTRUM", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text("Waiting for receiver", fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
                        SpectrumPlaceholder(Modifier.fillMaxWidth().height(170.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("LOW", color = Color.Gray, fontSize = 10.sp)
                            Text("FREQUENCY DISPLAY", color = Color.Gray, fontSize = 10.sp)
                            Text("HIGH", color = Color.Gray, fontSize = 10.sp)
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("RECEIVER CONTROLS", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text("USB bulk transport is ready. Tuner initialisation, frequency control and IQ streaming are still to be connected.", color = Color(0xFFABB9C9), fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("AM", "NFM", "WFM", "USB").forEach {
                                AssistChip(onClick = {}, label = { Text(it) }, enabled = false)
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("POCKETSDR  •  RTL-SDR TRANSPORT", color = Color(0xFF64748B), fontSize = 10.sp, letterSpacing = 1.sp)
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
        drawPath(path, cyanStroke(), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5f))
    }
}

private fun cyanStroke() = Color(0xFF36D6D0)
