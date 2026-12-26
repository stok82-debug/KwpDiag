package app.kwpdiag

import android.app.*
import android.content.*
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.*
import com.hoho.android.usbserial.driver.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadScheduledExecutor()
    private var port: UsbSerialPort? = null
    private var ecu: Kwp1281? = null
    private var live = 0 // номер опрашиваемой группы, 0 = выкл.
    private lateinit var out: TextView
    private lateinit var logView: TextView
    private val lines = ArrayDeque<String>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setPadding(24, 24, 24, 24) }
        fun field(h: String, v: String) = EditText(this).apply { hint = h; setText(v); root.addView(this) }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() }; root.addView(this) }
        val addr = field("Адрес блока (hex): 01, 03, 17…", "01")
        val baud = field("Скорость: 10400, 9600, 4800", "10400")
        val grp = field("Группа 0–255", "1")
        button("Подключиться") {
            val a = addr.text.toString().toIntOrNull(16); val s = baud.text.toString().toIntOrNull()
            if (a != null && s != null) connect(a, s)
        }
        button("Читать ошибки") { run { it.readFaults() } }
        button("Стереть ошибки") {
            AlertDialog.Builder(this).setMessage("Стереть память ошибок?")
                .setPositiveButton("Стереть") { _, _ -> run { it.clearFaults(); "Стёрто" } }
                .setNegativeButton("Отмена", null).show()
        }
        button("Живые данные вкл/выкл") {
            val n = grp.text.toString().toIntOrNull()?.coerceIn(0, 255) ?: 0
            io.execute { live = if (live == 0) n else 0 }
        }
        button("Отключиться") { io.execute { runCatching { ecu?.end() }; close(); show("Отключено") } }
        out = TextView(this).apply { textSize = 20f; root.addView(this) }
        logView = TextView(this).apply { textSize = 11f; setTextIsSelectable(true); root.addView(this) }
        setContentView(ScrollView(this).apply { addView(root) })

        // Сессия KWP1281 рвётся без постоянного обмена блоками
        io.scheduleWithFixedDelay({
            val e = ecu ?: return@scheduleWithFixedDelay
            try { if (live > 0) show(e.group(live)) else e.keepAlive() }
            catch (x: Exception) { close(); show("Связь потеряна: ${x.message}") }
        }, 500, 300, TimeUnit.MILLISECONDS)
    }

    private fun show(s: String) = runOnUiThread { out.text = s }
    private fun log(s: String) = runOnUiThread {
        lines.addLast(s); if (lines.size > 100) lines.removeFirst()
        logView.text = lines.joinToString("\n")
    }

    private fun run(f: (Kwp1281) -> String) = io.execute {
        val e = ecu ?: return@execute show("Нет подключения")
        live = 0
        try { show(f(e)) } catch (x: Exception) { close(); show("Ошибка: ${x.message}") }
    }

    private fun connect(address: Int, baud: Int) {
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()
            ?: run { out.text = "Адаптер не найден"; return }
        if (!usb.hasPermission(driver.device)) {
            val pi = PendingIntent.getBroadcast(this, 0, Intent("app.kwpdiag.USB").setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
            usb.requestPermission(driver.device, pi)
            out.text = "Разрешите доступ и нажмите ещё раз"
            return
        }
        out.text = "Подключение…"
        io.execute {
            try {
                close()
                val p = driver.ports[0]
                p.open(usb.openDevice(driver.device) ?: error("USB не открылся"))
                port = p
                (p as? FtdiSerialDriver.FtdiSerialPort)?.setLatencyTimer(2)
                val k = Kwp1281(p, ::log)
                show(k.connect(address, baud))
                ecu = k
            } catch (x: Exception) { close(); show("Ошибка: ${x.message}") }
        }
    }

    private fun close() { ecu = null; live = 0; runCatching { port?.close() }; port = null }

    override fun onDestroy() { io.execute { close() }; io.shutdown(); super.onDestroy() }
}
