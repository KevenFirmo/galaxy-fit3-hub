package com.fit3.livemap

import android.bluetooth.BluetoothAdapter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Validates and installs .f3x watch apps directly from the Android phone to the Galaxy Fit3
 * Application Hub (/user/hub/a00.f3x .. a15.f3x) over Bluetooth RFCOMM — no PC required!
 */
object F3xInstaller {
    private const val MAGIC = 0x31583346          // "F3X1"
    private const val FW_ID = 0xDF60A3CC.toInt()  // crc32("R390XXU0AZA3")
    private const val HEADER_SIZE = 64
    private const val ICON_SIZE = 2112

    data class F3xInfo(val name: String, val imageSize: Int)

    fun validate(data: ByteArray): F3xInfo {
        if (data.size < HEADER_SIZE + ICON_SIZE + 16) {
            throw IllegalArgumentException("Arquivo .f3x muito pequeno")
        }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        val ver = bb.short.toInt() and 0xFFFF
        val flags = bb.short.toInt() and 0xFFFF
        val fwId = bb.int
        val imgSize = bb.int
        val appOff = bb.int
        val relocLen = bb.int
        val expectedCrc = bb.int
        val nameBytes = ByteArray(24)
        bb.get(nameBytes)

        if (magic != MAGIC || ver != 1 || flags != 0) {
            throw IllegalArgumentException("Nao e um arquivo .f3x valido")
        }
        if (fwId != FW_ID) {
            throw IllegalArgumentException("Firmware incompativel (esperado R390XXU0AZA3)")
        }
        val expectedTotal = HEADER_SIZE + ICON_SIZE + imgSize + relocLen
        if (data.size != expectedTotal || imgSize < 16 || imgSize > 32768 || appOff < 0 || appOff >= imgSize) {
            throw IllegalArgumentException("Tamanho/cabecalho .f3x invalido")
        }
        val actualCrc = CRC32().apply { update(data, HEADER_SIZE, data.size - HEADER_SIZE) }.value.toInt()
        if (actualCrc != expectedCrc) {
            throw IllegalArgumentException("CRC invalido: arquivo .f3x corrompido")
        }
        val name = nameBytes.takeWhile { it.toInt() != 0 }.toByteArray().toString(Charsets.US_ASCII)
        return F3xInfo(name, imgSize)
    }

    fun install(adapter: BluetoothAdapter, mac: String, data: ByteArray, slot: Int = 1): String {
        val info = validate(data)
        val targetSlot = if (info.name.equals("Live Map", ignoreCase = true)) 0 else slot.coerceIn(0, 15)
        val remotePath = String.format("/user/hub/a%02d.f3x", targetSlot)
        val client = Fit3RfcommClient(adapter)
        try {
            client.sendFile(mac, data, remotePath)
        } finally {
            client.close()
        }
        return "'${info.name}' instalado no slot $targetSlot ($remotePath)"
    }
}
