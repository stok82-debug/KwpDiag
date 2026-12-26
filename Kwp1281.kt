package app.kwpdiag

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.IOException

class Block(val title: Int, val data: IntArray)

/** Все методы вызывать из одного фонового потока. */
class Kwp1281(private val port: UsbSerialPort, private val log: (String) -> Unit) {
    private val rx = ArrayDeque<Int>()
    private val buf = ByteArray(64)
    private var counter = 0

    private fun read(timeout: Long = 1000): Int {
        val end = System.currentTimeMillis() + timeout
        while (rx.isEmpty()) {
            if (System.currentTimeMillis() > end) throw IOException("Таймаут K-line")
            val n = port.read(buf, 20)
            for (i in 0 until n) rx.addLast(buf[i].toInt() and 0xFF)
        }
        return rx.removeFirst()
    }

    /** K-line полудуплексная: каждый отправленный байт возвращается эхом. */
    private fun write(b: Int) {
        port.write(byteArrayOf(b.toByte()), 500)
        if (read() != b) throw IOException("Неверное эхо")
    }

    private fun fiveBaud(address: Int) {
        val bits = mutableListOf(0)
        for (i in 0..6) bits += (address shr i) and 1
        bits += if (Integer.bitCount(address and 0x7F) % 2 == 0) 1 else 0 // нечётность
        bits += 1
        val start = System.nanoTime()
        bits.forEachIndexed { i, bit ->
            port.setBreak(bit == 0)
            val left = (start + (i + 1) * 200_000_000L - System.nanoTime()) / 1_000_000
            if (left > 0) Thread.sleep(left)
        }
    }

    /** Возвращает паспортные строки блока. */
    fun connect(address: Int, baud: Int): String {
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        Thread.sleep(400)
        fiveBaud(address)
        port.purgeHwBuffers(true, true)
        rx.clear()
        var tries = 0
        while (read(2000) != 0x55) if (++tries > 4) throw IOException("Нет синхробайта, смените скорость")
        val k1 = read(); val k2 = read()
        log("Ключи %02X %02X".format(k1, k2))
        Thread.sleep(35)
        write(k2 xor 0xFF)
        counter = 0
        return readText()
    }

    private fun receive(): Block {
        val len = read(1500)
        if (len < 3) throw IOException("Неверная длина блока")
        ack(len)
        val body = IntArray(len - 1) { read().also { b -> ack(b) } }
        if (read() != 0x03) throw IOException("Нет конца блока")
        counter = body[0]
        log("RX %02X: %s".format(body[1], body.drop(2).joinToString(" ") { "%02X".format(it) }))
        return Block(body[1], body.copyOfRange(2, body.size))
    }

    private fun ack(b: Int) { Thread.sleep(2); write(b xor 0xFF) }

    private fun send(title: Int, vararg data: Int) {
        Thread.sleep(30)
        counter = (counter + 1) and 0xFF
        val bytes = intArrayOf(data.size + 3, counter, title, *data)
        for (b in bytes) {
            write(b)
            if (read() != (b xor 0xFF)) throw IOException("Блок не подтвердил байт")
            Thread.sleep(2)
        }
        write(0x03)
        log("TX %02X".format(title))
    }

    private fun readText(): String {
        val text = StringBuilder()
        while (true) {
            val b = receive()
            if (b.title == 0x09) return text.toString()
            if (b.title == 0xF6) text.append(String(CharArray(b.data.size) { (b.data[it] and 0x7F).toChar() })).append('\n')
            send(0x09)
        }
    }

    fun keepAlive() { send(0x09); receive() }

    fun readFaults(): String {
        send(0x07)
        val out = mutableListOf<String>()
        while (true) {
            val b = receive()
            if (b.title == 0x09) break
            if (b.title != 0xFC) throw IOException("Неожиданный ответ ${b.title}")
            b.data.toList().chunked(3).filter { it.size == 3 }.forEach { (h, l, s) ->
                if (h != 0xFF || l != 0xFF) out += "%05d  статус %02X".format(h * 256 + l, s)
            }
            send(0x09)
        }
        return if (out.isEmpty()) "Ошибок нет" else out.joinToString("\n")
    }

    fun clearFaults() { send(0x05); if (receive().title == 0x0A) throw IOException("Блок отказал") }

    fun group(n: Int): String {
        send(0x29, n)
        val b = receive()
        if (b.title != 0xE7) return "Группа $n недоступна"
        return b.data.toList().chunked(3).filter { it.size == 3 }.mapIndexed { i, (f, a, v) ->
            val x = a.toDouble(); val y = v.toDouble()
            "${i + 1}: " + when (f) {
                1 -> "%.0f об/мин".format(0.2 * x * y)
                2 -> "%.1f %%".format(0.002 * x * y)
                5 -> "%.1f °C".format(x * (y - 100) * 0.1)
                6 -> "%.2f В".format(0.001 * x * y)
                7 -> "%.0f км/ч".format(0.01 * x * y)
                18 -> "%.0f мбар".format(0.04 * x * y)
                19 -> "%.1f л".format(0.01 * x * y)
                else -> "формула $f: $a, $v"
            }
        }.joinToString("\n")
    }

    fun end() { send(0x06) }
}
