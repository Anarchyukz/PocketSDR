package uk.co.anarchyukz.pocketsdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/**
 * Low-level Android USB transport for an RTL2832U receiver.
 *
 * This deliberately contains no tuner or demodulator register sequences yet:
 * those belong to the RTL2832U/R820T2 driver layer. It provides the two USB
 * primitives that layer needs while keeping the claimed interface owned by
 * MainActivity for the lifetime of the connection.
 */
class RtlUsbTransport(
    private val connection: UsbDeviceConnection,
    usbInterface: UsbInterface
) {
    private val bulkIn: UsbEndpoint? = (0 until usbInterface.endpointCount)
        .map { usbInterface.getEndpoint(it) }
        .firstOrNull {
            it.direction == UsbConstants.USB_DIR_IN &&
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }

    val hasBulkInput: Boolean
        get() = bulkIn != null

    /** Send an RTL-SDR vendor control request. Returns bytes transferred or a negative error. */
    fun control(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        data: ByteArray,
        timeoutMs: Int = 300
    ): Int = connection.controlTransfer(
        requestType, request, value, index, data, data.size, timeoutMs
    )

    /** Read one block of unsigned interleaved RTL-SDR IQ bytes from the bulk-IN endpoint. */
    fun readIq(buffer: ByteArray, timeoutMs: Int = 500): Int {
        val endpoint = bulkIn ?: return -1
        return connection.bulkTransfer(endpoint, buffer, buffer.size, timeoutMs)
    }

    fun close() {
        // The UsbDeviceConnection and claimed interface are owned by MainActivity.
    }
}
