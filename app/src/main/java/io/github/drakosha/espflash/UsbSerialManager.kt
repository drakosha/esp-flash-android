package io.github.drakosha.espflash

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.ByteArrayOutputStream

/**
 * Обёртка над usb-serial-for-android: открытие порта, потокобезопасный буфер
 * чтения и управление линиями DTR/RTS. Протокол esptool живёт в JS —
 * см. assets/flash.html.
 */
class UsbSerialManager(private val context: Context, private val webView: WebView) {

    companion object {
        const val ACTION_USB_PERMISSION = "io.github.drakosha.espflash.USB_PERMISSION"
        private const val TAG = "UsbSerial"
        private const val BAUD_RATE = 115200
    }

    private var port: UsbSerialPort? = null
    private var readThread: Thread? = null
    @Volatile private var running = false

    // Чтение чип→хост в потокобезопасный буфер, JS тянет через
    // readBufferedBase64() (pull). Push каждого чанка в JS через
    // webView.evaluateJavascript на UI-потоке (он занят DOM прогресса и лога)
    // терял и задерживал ответы чипа на блоки записи.
    private val readBuf = ByteArrayOutputStream()
    private val readLock = Any()

    /** Первое подключённое устройство, для которого есть serial-драйвер. */
    fun findDevice(): UsbDevice? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val prober = UsbSerialProber.getDefaultProber()
        return usbManager.deviceList.values.find { prober.probeDevice(it) != null }
    }

    fun describeDevice(device: UsbDevice): String {
        val vid = String.format("0x%04x", device.vendorId)
        val pid = String.format("0x%04x", device.productId)
        val name = device.productName ?: "USB serial"
        return "$name ($vid:$pid)"
    }

    fun connect(): String {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = findDevice() ?: return "error: no USB serial device"

        if (!usbManager.hasPermission(device)) return "error: no USB permission"

        val driver = UsbSerialProber.getDefaultProber().probeDevice(device)
            ?: return "error: no driver for device"

        val connection = usbManager.openDevice(driver.device)
            ?: return "error: cannot open device"

        port = driver.ports[0]
        try {
            port!!.open(connection)
            port!!.setParameters(BAUD_RATE, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // pyserial (а значит и десктопный esptool) поднимает DTR/RTS при открытии
            // порта, usb-serial-for-android оставляет обе линии в 0. Без этого
            // ESP32-S3 USB-Serial/JTAG не разгребает OUT-endpoint и любая запись
            // висит до таймаута (SerialTimeoutException, rc=-1) — sync не проходит
            // никогда, ни в download mode, ни в обычном.
            port!!.dtr = true
            port!!.rts = true
            Log.i(TAG, "initial signals dtr=${port!!.dtr} rts=${port!!.rts}")
        } catch (e: Exception) {
            Log.e(TAG, "open failed", e)
            return "error: ${e.message}"
        }

        running = true
        readThread = Thread { readLoop() }.apply { start() }
        Log.i(TAG, "Connected to ${describeDevice(device)}")
        return "ok"
    }

    fun disconnect() {
        running = false
        readThread?.interrupt()
        readThread = null
        try { port?.close() } catch (_: Exception) {}
        port = null
        synchronized(readLock) { readBuf.reset() }
        webView.post {
            webView.evaluateJavascript("window.__usbDisconnected && window.__usbDisconnected()", null)
        }
    }

    // Пейсинг хост→чип отключён (WRITE_CHUNK большой, WRITE_PACING_MS=0):
    // per-block retry в flash.html ловит провалы блоков с первой повторной
    // попытки и работает в ~5 раз быстрее пейсинга 64 Б / 2 мс. Инфраструктура
    // оставлена — на проблемной связке железа и кабеля можно вернуть пейсинг.
    private val WRITE_CHUNK = 65536
    private val WRITE_PACING_MS = 0L

    fun write(data: ByteArray) {
        try {
            val p = port ?: return
            if (data.size <= WRITE_CHUNK) {
                p.write(data, 2000)
                return
            }
            var off = 0
            while (off < data.size) {
                val n = minOf(WRITE_CHUNK, data.size - off)
                p.write(data.copyOfRange(off, off + n), 2000)
                off += n
                if (WRITE_PACING_MS > 0) Thread.sleep(WRITE_PACING_MS)
            }
        } catch (e: Exception) { Log.e(TAG, "write error", e) }
    }

    fun setSignals(rts: Int, dtr: Int) {
        try {
            if (rts != -1) port?.rts = rts != 0
            if (dtr != -1) port?.dtr = dtr != 0
        } catch (e: Exception) { Log.e(TAG, "setSignals error", e) }
    }

    fun hasPermission(device: UsbDevice): Boolean {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.hasPermission(device)
    }

    fun requestPermission(device: UsbDevice) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        // Android 14+ (targetSdk 34+) запрещает mutable PendingIntent с implicit
        // Intent — Intent должен быть explicit (setPackage), иначе
        // IllegalArgumentException и краш при USB_DEVICE_ATTACHED.
        val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val intent = PendingIntent.getBroadcast(context, 0, permIntent, flags)
        usbManager.requestPermission(device, intent)
    }

    /** Слить накопленный буфер чтения в base64 (или "" если пусто). */
    fun readBufferedBase64(): String {
        synchronized(readLock) {
            if (readBuf.size() == 0) return ""
            val data = readBuf.toByteArray()
            readBuf.reset()
            return Base64.encodeToString(data, Base64.NO_WRAP)
        }
    }

    private fun readLoop() {
        val buf = ByteArray(16384)
        while (running) {
            try {
                val len = port?.read(buf, 50) ?: break
                if (len > 0) {
                    synchronized(readLock) { readBuf.write(buf, 0, len) }
                }
            } catch (e: Exception) {
                if (running) Log.e(TAG, "read error", e)
                break
            }
        }
    }
}
