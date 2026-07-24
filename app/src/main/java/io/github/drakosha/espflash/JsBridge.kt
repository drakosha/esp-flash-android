package io.github.drakosha.espflash

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface

/**
 * Мост WebView ↔ Android. Всё, что JS не может сделать сам: USB-порт, чтение
 * assets и файлов, выбранных пользователем через системный пикер.
 */
class JsBridge(
    private val context: Context,
    private val usbManager: UsbSerialManager,
    private val files: FileSlots
) {
    companion object {
        private const val TAG = "JsBridge"
    }

    /** Слоты выбранных пользователем файлов — заполняются из MainActivity. */
    interface FileSlots {
        fun pick(slot: Int)
        fun uriOf(slot: Int): Uri?
        fun nameOf(slot: Int): String
        fun sizeOf(slot: Int): Long
    }

    @JavascriptInterface
    fun connect(): String = usbManager.connect()

    @JavascriptInterface
    fun disconnect() = usbManager.disconnect()

    /**
     * Старт-проверка: устройство уже подключено на момент загрузки страницы?
     * Вызывается из JS после его готовности (pull), а не push из onCreate в
     * гонке с webView.loadUrl. "connected" — готово; "pending" — запрошено
     * разрешение (connected придёт броадкастом); "none" — устройства нет.
     */
    @JavascriptInterface
    fun checkConnection(): String {
        val device = usbManager.findDevice() ?: return "none"
        return if (usbManager.hasPermission(device)) {
            "connected"
        } else {
            usbManager.requestPermission(device)
            "pending"
        }
    }

    /** Человекочитаемое имя подключённого устройства ("" если его нет). */
    @JavascriptInterface
    fun deviceInfo(): String {
        val device = usbManager.findDevice() ?: return ""
        return usbManager.describeDevice(device)
    }

    @JavascriptInterface
    fun write(b64: String) {
        usbManager.write(Base64.decode(b64, Base64.NO_WRAP))
    }

    /** Pull-чтение: слитый буфер порта в base64 ("" если данных нет). */
    @JavascriptInterface
    fun readData(): String = usbManager.readBufferedBase64()

    @JavascriptInterface
    fun setSignals(rts: Int, dtr: Int) = usbManager.setSignals(rts, dtr)

    /**
     * Манифест зашитой в APK прошивки (assets/firmware.json) или "" если её нет.
     * Формат: {"name": "...", "version": "...",
     *          "parts": [{"file": "bootloader.bin", "offset": "0x0"}, ...]}
     * Есть манифест — приложение работает в один тап, нет — показывает пикер.
     */
    @JavascriptInterface
    fun embeddedManifest(): String {
        return try {
            context.assets.open("firmware.json").use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun readAssetBase64(name: String): String {
        return try {
            val bytes = context.assets.open(name).use { it.readBytes() }
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "readAsset failed: $name", e)
            ""
        }
    }

    /** Открыть системный пикер для слота; результат придёт в window.__filePicked. */
    @JavascriptInterface
    fun pickFile(slot: Int) = files.pick(slot)

    @JavascriptInterface
    fun pickedName(slot: Int): String = files.nameOf(slot)

    @JavascriptInterface
    fun pickedSize(slot: Int): String = files.sizeOf(slot).toString()

    @JavascriptInterface
    fun readPickedBase64(slot: Int): String {
        val uri = files.uriOf(slot) ?: return ""
        return try {
            val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "readPicked failed: slot $slot", e)
            ""
        }
    }
}
