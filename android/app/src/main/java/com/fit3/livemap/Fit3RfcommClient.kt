package com.fit3.livemap

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

/**
 * High-speed persistent Bluetooth RFCOMM file uploader for Samsung Galaxy Fit3.
 *
 * Reuses the open RFCOMM channel 29 socket across frames for smooth, low-latency map updates,
 * and automatically reconnects if the link drops.
 */
class Fit3RfcommClient(private val adapter: BluetoothAdapter) {

    companion object {
        val SPP_UUID: UUID = UUID.fromString("db764ac8-4b08-7f25-aafe-59d03c27bae3")
        const val RFCOMM_CHANNEL = 29
        const val BLOCK_SIZE = 39600
        const val REMOTE_MAP_PATH = "/user/map/live.f3m"
    }

    private var activeSocket: BluetoothSocket? = null
    private var activeMac: String? = null

    @Synchronized
    fun close() {
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
        activeMac = null
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun sendFile(macAddress: String, data: ByteArray, remotePath: String = REMOTE_MAP_PATH) {
        val normMac = macAddress.uppercase()
        // Try reusing open socket first for maximum frame rate; reconnect once on failure
        try {
            val sock = ensureSocket(normMac)
            transferOnSocket(sock, data, remotePath)
        } catch (_: IOException) {
            close()
            val sock = ensureSocket(normMac)
            transferOnSocket(sock, data, remotePath)
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureSocket(normMac: String): BluetoothSocket {
        val cur = activeSocket
        if (cur != null && cur.isConnected && activeMac == normMac) {
            return cur
        }
        close()
        val device: BluetoothDevice = adapter.getRemoteDevice(normMac)
        val sock = openSocket(device)
        activeSocket = sock
        activeMac = normMac
        return sock
    }

    private fun transferOnSocket(sock: BluetoothSocket, data: ByteArray, remotePath: String) {
        val inp = sock.inputStream
        val out = sock.outputStream
        drain(inp)

        sendAscii(out, "300")
        expectAscii(inp, "300")

        sendAscii(out, "33bin,$remotePath,${data.size}")
        expectAscii(inp, "330")

        var offset = 0
        while (offset < data.size) {
            val len = minOf(BLOCK_SIZE, data.size - offset)
            val crc = CRC32().apply { update(data, offset, len) }.value
            val crcBytes = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(crc.toInt())
                .array()

            out.write(data, offset, len)
            out.write(crcBytes)
            out.flush()
            expectAscii(inp, "310")
            offset += len
        }

        sendAscii(out, "32")
        expectAscii(inp, "320")

        Thread.sleep(250)

        sendAscii(out, "34")
        expectAscii(inp, "340")
    }

    /**
     * Reads a file from the Galaxy Fit3 over RFCOMM using the 061/062 export protocol.
     * Returns null if the file does not exist on the watch.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun readFile(macAddress: String, remotePath: String, maxBytes: Int = 2 * 1024 * 1024): ByteArray? {
        val normMac = macAddress.uppercase()
        return try {
            val sock = ensureSocket(normMac)
            readOnSocket(sock, remotePath, maxBytes)
        } catch (_: IOException) {
            close()
            val sock = ensureSocket(normMac)
            readOnSocket(sock, remotePath, maxBytes)
        }
    }

    private fun readOnSocket(sock: BluetoothSocket, remotePath: String, maxBytes: Int): ByteArray? {
        val inp = sock.inputStream
        val out = sock.outputStream
        drain(inp)

        val cmd = ("061" + remotePath).toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        out.write(cmd)
        out.flush()

        val hdr = readExactBytes(inp, 5)
        if (hdr[0].toInt() != 0x40) {
            drain(inp)
            return null
        }
        val total = ByteBuffer.wrap(hdr, 1, 4).order(ByteOrder.BIG_ENDIAN).int
        if (total < 0 || total > maxBytes) throw IOException("Invalid remote size: $total")

        val outBuf = java.io.ByteArrayOutputStream(total)
        while (outBuf.size() < total) {
            sendAscii(out, "062")
            val bh = readExactBytes(inp, 5)
            if (bh[0].toInt() != 0x40) throw IOException("Unexpected block header")
            val blen = ByteBuffer.wrap(bh, 1, 4).order(ByteOrder.BIG_ENDIAN).int
            if (blen <= 0) break
            val chunk = readExactBytes(inp, blen)
            readExactBytes(inp, 4) // checksum
            outBuf.write(chunk)
        }
        // Closing 062 to end export cleanly
        sendAscii(out, "062")
        Thread.sleep(80)
        drain(inp)
        return outBuf.toByteArray()
    }

    private fun readExactBytes(inp: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var got = 0
        val deadline = System.currentTimeMillis() + 15_000L
        while (got < count) {
            if (System.currentTimeMillis() > deadline) throw IOException("Timeout reading $count bytes")
            val n = inp.read(buf, got, count - got)
            if (n < 0) throw IOException("Watch closed RFCOMM connection")
            got += n
        }
        return buf
    }

    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice): BluetoothSocket {
        return try {
            val s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            Thread.sleep(150)
            s
        } catch (primary: IOException) {
            val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(device, RFCOMM_CHANNEL) as BluetoothSocket
            s.connect()
            Thread.sleep(150)
            s
        }
    }

    private fun sendAscii(out: OutputStream, text: String) {
        out.write(text.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun expectAscii(inp: InputStream, expected: String) {
        val buf = ByteArray(expected.length)
        var got = 0
        val deadline = System.currentTimeMillis() + 8_000L
        while (got < buf.size) {
            if (System.currentTimeMillis() > deadline) {
                throw IOException("Timeout waiting for '$expected'")
            }
            val n = inp.read(buf, got, buf.size - got)
            if (n < 0) throw IOException("Watch closed RFCOMM connection")
            got += n
        }
        val actual = String(buf, Charsets.US_ASCII)
        if (actual != expected) {
            throw IOException("Watch rejected transfer: expected '$expected', got '$actual'")
        }
    }

    private fun drain(inp: InputStream) {
        while (inp.available() > 0) {
            inp.read()
        }
    }
}
