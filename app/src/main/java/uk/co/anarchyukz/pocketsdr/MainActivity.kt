package uk.co.anarchyukz.pocketsdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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

class MainActivity : ComponentActivity() {
    private lateinit var usbManager: UsbManager
    private var usbStatus by mutableStateOf("Looking for RTL-SDR devices")
    private var deviceName by mutableStateOf("No SDR connected")

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    usbStatus = "USB permission granted"
                    deviceName = device.productName ?: "RTL-SDR USB device"
                } else {
                    usbStatus = "USB permission denied"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(USB_SERVICE) as UsbManager
        registerReceiver(permissionReceiver, IntentFilter(ACTION_USB_PERMISSION), RECEIVER_NOT_EXPORTED)
        refreshDevices()
        setContent {
            PocketSdrScreen(
                usbStatus = usbStatus,
                deviceName = deviceName,
                onRefresh = { refreshDevices() }
            )
        }
    }

    private fun refreshDevices() {
        val devices = usbManager.deviceList.values
        val rtl = devices.firstOrNull { it.vendorId == 0x0bda || it.productId == 0x2838 }
        if (rtl == null) {
            usbStatus = if (devices.isEmpty()) "No USB SDR detected" else "${devices.size} USB device(s) found — no RTL-SDR identified"
            deviceName = "Connect your Nano 3 using USB-C OTG"
            return
        }
        deviceName = rtl.productName ?: "RTL-SDR compatible device"
        if (usbManager.hasPermission(rtl)) {
            usbStatus = "Device connected — permission already granted"
        } else {
            usbStatus = "RTL-SDR detected — requesting USB permission"
            val intent = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(rtl, intent)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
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
                        Text("Tuning and live demodulation will be enabled after the USB tuner driver is integrated.", color = Color(0xFFABB9C9), fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("AM", "NFM", "WFM", "USB").forEach {
                                AssistChip(onClick = {}, label = { Text(it) }, enabled = false)
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("POCKETSDR  •  EARLY DEVELOPMENT BUILD", color = Color(0xFF64748B), fontSize = 10.sp, letterSpacing = 1.sp)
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
