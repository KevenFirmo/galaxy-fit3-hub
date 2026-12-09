package com.fit3.livemap

import android.bluetooth.BluetoothAdapter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer

/**
 * Encodes and pushes the To-Do checklist with optional time badges (/user/todo.dat, 584 bytes, magic "TOD2")
 * directly to the Galaxy Fit3 over Bluetooth RFCOMM.
 */
object TodoSync {
    private const val MAGIC = 0x32444F54   // "TOD2"
    private const val MAX_ITEMS = 16
    private const val TIME_LEN = 8
    private const val ITEM_LEN = 28
    const val REMOTE_PATH = "/user/todo.dat"

    data class Task(val time: String, val title: String)

    fun encode(tasks: List<Task>, doneMask: Int = 0): ByteArray {
        val list = tasks.filter { it.title.isNotBlank() }.take(MAX_ITEMS)
        val bb = ByteBuffer.allocate(8 + MAX_ITEMS * (TIME_LEN + ITEM_LEN)).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.putShort(list.size.toShort())
        bb.putShort(doneMask.toShort())
        for (i in 0 until MAX_ITEMS) {
            bb.put(toAsciiFixed(if (i < list.size) list[i].time.trim() else "", TIME_LEN))
        }
        for (i in 0 until MAX_ITEMS) {
            bb.put(toAsciiFixed(if (i < list.size) list[i].title.trim() else "", ITEM_LEN))
        }
        return bb.array()
    }

    fun send(adapter: BluetoothAdapter, mac: String, tasks: List<Task>, doneMask: Int = 0) {
        val data = encode(tasks, doneMask)
        val client = Fit3RfcommClient(adapter)
        try {
            client.sendFile(mac, data, REMOTE_PATH)
        } finally {
            client.close()
        }
    }

    private fun toAsciiFixed(text: String, len: Int): ByteArray {
        val norm = Normalizer.normalize(text, Normalizer.Form.NFD)
        val clean = buildString {
            for (ch in norm) if (ch.code in 32..126) append(ch)
        }
        val bytes = ByteArray(len)
        val src = clean.toByteArray(Charsets.US_ASCII)
        System.arraycopy(src, 0, bytes, 0, minOf(src.size, len - 1))
        return bytes
    }
}
