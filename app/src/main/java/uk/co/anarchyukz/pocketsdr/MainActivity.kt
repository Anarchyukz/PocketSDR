package uk.co.anarchyukz.pocketsdr

import android.content.BroadcastReceiver
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

private const val REALTEK_VENDOR_ID = 0x0BDA
private val RTL_SDR_PRODUCT_IDS = setOf(0x2832, 0x2838, 0x2831, 0x2833, 0x2837, 0x2848)
private const val RTL_TCP_PORT = 1234
private const val START_FREQUENCY_HZ = 100_000_000L
private const val SAMPLE_RATE = 2_048_000L
private const val FFT_SIZE = 1024
private const val DISPLAY_BINS = 256
private const val WATERFALL_ROWS = 72
private const val AUDIO_RATE = 48_000

class MainActivity : ComponentActivity() {
    private lateinit var usbManager: UsbManager
    private var activeDriver: RtlSdrDevice? = null
    private var tcpSocket: Socket? = null
    private var streamThread: Thread? = null
    private var sessionId = 0
    private var usbStatus by mutableStateOf("Looking for RTL-SDR devices")
    private var deviceName by mutableStateOf("No SDR connected")
    private var iqBytes by mutableStateOf(0L)
    private var centreFrequencyHz by mutableStateOf(START_FREQUENCY_HZ)
    private var audioEnabled by mutableStateOf(false)
    @Volatile private var audioTrack: AudioTrack? = null
    private val fmAudioProcessor = FmAudioProcessor()
    private var spectrum by mutableStateOf(FloatArray(DISPLAY_BINS))
    private var waterfall by mutableStateOf<List<FloatArray>>(emptyList())

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (device != null && isRtlSdr(device)) {
                    closeDevice()
                    usbStatus = "SDR disconnected"
                    deviceName = "No SDR connected"
                    iqBytes = 0L
                    spectrum = FloatArray(DISPLAY_BINS)
                    waterfall = emptyList()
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
                spectrum = spectrum,
                waterfall = waterfall,
                centreFrequencyHz = centreFrequencyHz,
                audioEnabled = audioEnabled,
                onRefresh = { refreshDevices() },
                onStop = { closeDevice() },
                onTune = { frequencyHz -> tuneFrequency(frequencyHz) },
                onAudioToggle = { toggleAudio() }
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
        centreFrequencyHz = START_FREQUENCY_HZ
        spectrum = FloatArray(DISPLAY_BINS)
        waterfall = emptyList()
        fmAudioProcessor.reset()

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
                "-a 127.0.0.1 -p $RTL_TCP_PORT -f $START_FREQUENCY_HZ -s $SAMPLE_RATE -g 24"
            )
            usbStatus = "RTL-SDR detected — requesting USB access"
            driver.openAsync(arguments)
        } catch (error: Throwable) {
            activeDriver = null
            usbStatus = "Driver start failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun startIqStream(thisSession: Int) {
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
                    if (thisSession == sessionId) usbStatus = "Live spectrum — 100.000 MHz"
                }

                val buffer = ByteArray(64 * 1024)
                val iSamples = FloatArray(FFT_SIZE)
                val qSamples = FloatArray(FFT_SIZE)
                var sampleIndex = 0
                var total = 0L
                var lastDisplayNanos = 0L
                val audioPcm = ShortArray(1024)
                var audioPcmCount = 0

                while (!socket.isClosed) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count

                    var offset = 0
                    while (offset + 1 < count) {
                        val iValue = ((buffer[offset].toInt() and 0xFF) - 127.5f) / 127.5f
                        val qValue = ((buffer[offset + 1].toInt() and 0xFF) - 127.5f) / 127.5f
                        iSamples[sampleIndex] = iValue
                        qSamples[sampleIndex] = qValue
                        if (audioEnabled) {
                            val track = audioTrack
                            if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                val pcm = fmAudioProcessor.process(iValue, qValue)
                                if (pcm >= 0) {
                                    audioPcm[audioPcmCount++] = pcm.toShort()
                                    if (audioPcmCount == audioPcm.size) {
                                        track.write(audioPcm, 0, audioPcmCount, AudioTrack.WRITE_BLOCKING)
                                        audioPcmCount = 0
                                    }
                                }
                            }
                        }
                        sampleIndex++
                        offset += 2

                        if (sampleIndex == FFT_SIZE) {
                            val now = System.nanoTime()
                            if (now - lastDisplayNanos >= 80_000_000L) {
                                val bins = SpectrumMath.calculate(iSamples, qSamples)
                                runOnUiThread {
                                    if (thisSession == sessionId) {
                                        spectrum = bins
                                        waterfall = (waterfall + listOf(bins)).takeLast(WATERFALL_ROWS)
                                    }
                                }
                                lastDisplayNanos = now
                            }
                            sampleIndex = 0
                        }
                    }

                    val track = audioTrack
                    if (audioEnabled && track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING && audioPcmCount > 0) {
                        track.write(audioPcm, 0, audioPcmCount, AudioTrack.WRITE_BLOCKING)
                        audioPcmCount = 0
                    }
                    runOnUiThread {
                        if (thisSession == sessionId) iqBytes = total
                    }
                }
                if (thisSession == sessionId) runOnUiThread { usbStatus = "IQ stream ended" }
            } catch (error: Throwable) {
                if (thisSession == sessionId && activeDriver != null) {
                    runOnUiThread {
                        if (thisSession == sessionId) usbStatus =
                            "IQ connection failed: ${error.message ?: error.javaClass.simpleName}"
                    }
                }
            }
        }, "PocketSDR-IQ").apply { isDaemon = true; start() }
    }

    private fun tuneFrequency(frequencyHz: Long) {
        if (frequencyHz !in 24_000_000L..1_766_000_000L) {
            usbStatus = "Frequency outside supported tuner range (24–1766 MHz)"
            return
        }
        val socket = tcpSocket
        if (socket == null || socket.isClosed || !socket.isConnected) {
            usbStatus = "Wait for the IQ stream before tuning"
            return
        }

        // Socket operations must never run on Android's UI thread.
        usbStatus = "Tuning…"
        Thread({
            try {
                val command = byteArrayOf(
                    0x01,
                    (frequencyHz shr 24).toByte(),
                    (frequencyHz shr 16).toByte(),
                    (frequencyHz shr 8).toByte(),
                    frequencyHz.toByte()
                )
                synchronized(socket) {
                    socket.getOutputStream().write(command)
                    socket.getOutputStream().flush()
                }
                runOnUiThread {
                    if (tcpSocket === socket && !socket.isClosed) {
                        centreFrequencyHz = frequencyHz
                        usbStatus = "Tuned to %.3f MHz".format(
                            java.util.Locale.US, frequencyHz / 1_000_000.0
                        )
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (tcpSocket === socket) {
                        usbStatus = "Tune failed: ${error.message ?: error.javaClass.simpleName}"
                    }
                }
            }
        }, "PocketSDR-Tune").apply { isDaemon = true; start() }
    }

    private fun toggleAudio() {
        if (audioEnabled) {
            audioEnabled = false
            try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.release() } catch (_: Exception) {}
            audioTrack = null
            usbStatus = "FM audio stopped"
            return
        }
        try {
            val minBuffer = AudioTrack.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) throw IllegalStateException("Android audio output unavailable")
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minBuffer, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
            fmAudioProcessor.reset()
            audioEnabled = true
            usbStatus = "FM audio playing — tune to a broadcast FM station"
        } catch (error: Exception) {
            audioEnabled = false
            audioTrack = null
            usbStatus = "Audio start failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun closeDevice() {
        sessionId++
        try { tcpSocket?.close() } catch (_: Exception) {}
        tcpSocket = null
        streamThread = null
        activeDriver?.close()
        activeDriver = null
        audioEnabled = false
        try { audioTrack?.pause(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
    }

    override fun onDestroy() {
        closeDevice()
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}

private class FmAudioProcessor {
    private var previousI = 0f
    private var previousQ = 0f
    private var hasPrevious = false
    private val averageWindow = FloatArray(43)
    private var windowIndex = 0
    private var windowCount = 0
    private var windowSum = 0f
    private var samplePhase = 0
    private var deemphasis = 0f
    private val deemphasisAlpha = kotlin.math.exp(-1.0 / (AUDIO_RATE * 75.0e-6)).toFloat()

    fun reset() {
        previousI = 0f; previousQ = 0f; hasPrevious = false
        averageWindow.fill(0f); windowIndex = 0; windowCount = 0; windowSum = 0f
        samplePhase = 0; deemphasis = 0f
    }

    fun process(i: Float, q: Float): Int {
        if (!hasPrevious) { previousI = i; previousQ = q; hasPrevious = true; return -1 }
        val cross = previousI * q - previousQ * i
        val dot = previousI * i + previousQ * q
        previousI = i; previousQ = q
        val discriminator = kotlin.math.atan2(cross, dot).toFloat() / Math.PI.toFloat()
        windowSum -= averageWindow[windowIndex]
        averageWindow[windowIndex] = discriminator
        windowSum += discriminator
        windowIndex = (windowIndex + 1) % averageWindow.size
        if (windowCount < averageWindow.size) windowCount++
        samplePhase += AUDIO_RATE
        if (samplePhase < SAMPLE_RATE.toInt()) return -1
        samplePhase -= SAMPLE_RATE.toInt()
        val filtered = windowSum / windowCount.coerceAtLeast(1)
        deemphasis = (1f - deemphasisAlpha) * filtered + deemphasisAlpha * deemphasis
        return (deemphasis * 28000f).toInt().coerceIn(-32768, 32767)
    }
}

private object SpectrumMath {
    fun calculate(iSamples: FloatArray, qSamples: FloatArray): FloatArray {
        val real = FloatArray(FFT_SIZE)
        val imag = FloatArray(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            val window = 0.5f - 0.5f * cos((2.0 * PI * i / (FFT_SIZE - 1)).toFloat())
            real[i] = iSamples[i] * window
            imag[i] = qSamples[i] * window
        }

        var j = 0
        for (i in 1 until FFT_SIZE) {
            var bit = FFT_SIZE shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }

        var length = 2
        while (length <= FFT_SIZE) {
            val angle = -2.0 * PI / length
            val stepReal = cos(angle).toFloat()
            val stepImag = sin(angle).toFloat()
            var start = 0
            while (start < FFT_SIZE) {
                var wr = 1f
                var wi = 0f
                for (k in 0 until length / 2) {
                    val even = start + k
                    val odd = even + length / 2
                    val tr = wr * real[odd] - wi * imag[odd]
                    val ti = wr * imag[odd] + wi * real[odd]
                    real[odd] = real[even] - tr
                    imag[odd] = imag[even] - ti
                    real[even] += tr
                    imag[even] += ti
                    val nextWr = wr * stepReal - wi * stepImag
                    wi = wr * stepImag + wi * stepReal
                    wr = nextWr
                }
                start += length
            }
            length = length shl 1
        }

        val output = FloatArray(DISPLAY_BINS)
        val binsPerPixel = FFT_SIZE / DISPLAY_BINS
        for (pixel in 0 until DISPLAY_BINS) {
            var peak = -120f
            for (sub in 0 until binsPerPixel) {
                val shifted = (pixel * binsPerPixel + sub + FFT_SIZE / 2) % FFT_SIZE
                val magnitude = sqrt(real[shifted] * real[shifted] + imag[shifted] * imag[shifted]) / FFT_SIZE
                val db = (20.0 * ln(magnitude.toDouble() + 1.0e-9) / ln(10.0)).toFloat()
                if (db > peak) peak = db
            }
            output[pixel] = ((peak + 90f) / 80f).coerceIn(0f, 1f)
        }
        return output
    }
}

@Composable
private fun PocketSdrScreen(
    usbStatus: String,
    deviceName: String,
    iqBytes: Long,
    spectrum: FloatArray,
    waterfall: List<FloatArray>,
    centreFrequencyHz: Long,
    audioEnabled: Boolean,
    onRefresh: () -> Unit,
    onStop: () -> Unit,
    onTune: (Long) -> Unit,
    onAudioToggle: () -> Unit
) {
    val bg = Color(0xFF090D14)
    val panel = Color(0xFF141C28)
    val cyan = Color(0xFF36D6D0)
    var frequencyInput by remember { mutableStateOf("%.3f".format(java.util.Locale.US, centreFrequencyHz / 1_000_000.0)) }
    LaunchedEffect(centreFrequencyHz) { frequencyInput = "%.3f".format(java.util.Locale.US, centreFrequencyHz / 1_000_000.0) }
    MaterialTheme(colorScheme = darkColorScheme(
        primary = cyan, background = bg, surface = panel,
        onBackground = Color(0xFFEAF1FA), onSurface = Color(0xFFEAF1FA)
    )) {
        Surface(Modifier.fillMaxSize(), color = bg) {
            Column(
                Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("POCKETSDR", color = cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text("Radio spectrum explorer", fontSize = 23.sp, fontWeight = FontWeight.Bold)
                    }
                    Icon(Icons.Default.Usb, contentDescription = "USB", tint = cyan, modifier = Modifier.size(30.dp))
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("RECEIVER", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text(deviceName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Text(usbStatus, color = Color(0xFFABB9C9), fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRefresh, modifier = Modifier.weight(1f)) { Text("Refresh") }
                            OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f)) { Text("Stop") }
                        }
                    }
                }
                Card(
                    modifier = Modifier.weight(1f, fill = false),
                    colors = CardDefaults.cardColors(containerColor = panel),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("LIVE SPECTRUM", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Text("Real-time FFT • 2.048 MS/s", color = Color(0xFFABB9C9), fontSize = 12.sp)
                        Button(onClick = onAudioToggle, modifier = Modifier.fillMaxWidth()) { Text(if (audioEnabled) "Stop audio" else "Play FM audio") }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = frequencyInput,
                                onValueChange = { frequencyInput = it },
                                modifier = Modifier.weight(1f),
                                label = { Text("Tune frequency (MHz)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                            )
                            Button(onClick = {
                                frequencyInput.toDoubleOrNull()?.let { mhz ->
                                    onTune((mhz * 1_000_000.0).toLong())
                                }
                            }) { Text("Tune") }
                        }
                        SpectrumPlot(spectrum, Modifier.fillMaxWidth().height(150.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("%.3f".format(java.util.Locale.US, (centreFrequencyHz - SAMPLE_RATE / 2) / 1_000_000.0), color = Color.Gray, fontSize = 10.sp)
                            Text("%.3f MHz".format(java.util.Locale.US, centreFrequencyHz / 1_000_000.0), color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text("%.3f".format(java.util.Locale.US, (centreFrequencyHz + SAMPLE_RATE / 2) / 1_000_000.0), color = Color.Gray, fontSize = 10.sp)
                        }
                        Text("WATERFALL", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        WaterfallPlot(waterfall, Modifier.fillMaxWidth().height(125.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Older", color = Color.Gray, fontSize = 10.sp)
                            Text("Live", color = Color.Gray, fontSize = 10.sp)
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("SIGNAL DATA", color = cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("IQ received", color = Color(0xFFABB9C9), fontSize = 12.sp)
                            Text("${iqBytes / 1024} KiB", color = cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        Text("Centre %.3f MHz  •  Span 2.048 MHz".format(java.util.Locale.US, centreFrequencyHz / 1_000_000.0), color = Color(0xFFABB9C9), fontSize = 11.sp)
                    }
                }
                Text("POCKETSDR  •  NATIVE RTL-SDR", color = Color(0xFF64748B), fontSize = 10.sp, letterSpacing = 1.sp)
            }
        }
    }
}

@Composable
private fun SpectrumPlot(values: FloatArray, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val grid = Color(0xFF263747)
        for (i in 0..4) {
            val y = size.height * i / 4f
            drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f)
        }
        for (i in 0..8) {
            val x = size.width * i / 8f
            drawLine(grid, Offset(x, 0f), Offset(x, size.height), 1f)
        }
        if (values.isEmpty()) return@Canvas
        val path = Path()
        values.forEachIndexed { index, value ->
            val x = size.width * index / (values.size - 1).coerceAtLeast(1)
            val y = size.height * (1f - value)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Color(0xFF36D6D0), style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f))
    }
}

@Composable
private fun WaterfallPlot(rows: List<FloatArray>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        drawRect(Color(0xFF07111D))
        if (rows.isEmpty()) return@Canvas
        val rowHeight = size.height / WATERFALL_ROWS
        val columnWidth = size.width / DISPLAY_BINS
        rows.forEachIndexed { rowIndex, bins ->
            val y = size.height - (rowIndex + 1) * rowHeight
            bins.forEachIndexed { binIndex, intensity ->
                val level = intensity.coerceIn(0f, 1f)
                val color = when {
                    level < 0.35f -> Color(
                        red = 0.02f + level * 0.10f,
                        green = 0.05f + level * 0.35f,
                        blue = 0.12f + level * 0.85f
                    )
                    level < 0.7f -> Color(
                        red = 0.02f + (level - 0.35f) * 1.5f,
                        green = 0.18f + (level - 0.35f) * 1.6f,
                        blue = 0.42f + (level - 0.35f) * 0.4f
                    )
                    else -> Color(
                        red = 0.55f + (level - 0.7f) * 1.5f,
                        green = 0.74f + (level - 0.7f) * 0.8f,
                        blue = 0.56f - (level - 0.7f) * 1.2f
                    )
                }
                drawRect(
                    color = color,
                    topLeft = Offset(binIndex * columnWidth, y),
                    size = Size(columnWidth + 0.5f, rowHeight + 0.5f)
                )
            }
        }
    }
}
