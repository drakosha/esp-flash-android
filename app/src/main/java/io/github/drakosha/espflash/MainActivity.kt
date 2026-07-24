package io.github.drakosha.espflash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity(), JsBridge.FileSlots {

    companion object {
        private const val STATE_PENDING_SLOT = "pendingSlot"
        private const val PREFS_SLOTS = "slots"
        private const val PREFS_KEYS = "keys"
        private const val STATE_URI = "uri."
        private const val STATE_NAME = "name."
        private const val STATE_SIZE = "size."
    }

    private lateinit var webView: WebView
    private lateinit var usbSerial: UsbSerialManager
    private lateinit var jsBridge: JsBridge

    private lateinit var picker: ActivityResultLauncher<Array<String>>
    private var pendingSlot: Int = -1
    private val slotUris = mutableMapOf<Int, Uri>()
    private val slotNames = mutableMapOf<Int, String>()
    private val slotSizes = mutableMapOf<Int, Long>()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbSerialManager.ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else
                        @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) notifyJs("connected") else notifyJs("permission_denied")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> onDeviceAttached()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> notifyJs("disconnected")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Не давать экрану гаснуть пока активити запущена — прошивка длинная,
        // пользователь следит за прогрессом; не требует WAKE_LOCK permission.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        usbSerial = UsbSerialManager(this, webView)
        jsBridge = JsBridge(this, usbSerial, this)

        picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            onFilePicked(uri)
        }
        pendingSlot = savedInstanceState?.getInt(STATE_PENDING_SLOT, -1) ?: -1
        loadSlots()

        setupWebView()
        registerUsbReceiver()

        webView.loadUrl("file:///android_asset/flash.html")

        intent?.let { handleUsbIntent(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    // Активити может быть уничтожена, пока открыт системный пикер файлов, —
    // без этого не к чему привязать пришедший результат.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PENDING_SLOT, pendingSlot)
    }

    /**
     * Слоты переживают перезапуск процесса: сами URI держим в prefs, право на
     * чтение взято persistable. Иначе страница (её состояние в localStorage)
     * считала бы разделы заполненными, а читать было бы нечего.
     */
    private fun loadSlots() {
        val prefs = getSharedPreferences(PREFS_SLOTS, MODE_PRIVATE)
        val persisted = contentResolver.persistedUriPermissions.map { it.uri }.toSet()
        prefs.getStringSet(PREFS_KEYS, emptySet())?.forEach { key ->
            val slot = key.toIntOrNull() ?: return@forEach
            val uri = prefs.getString("$STATE_URI$slot", null)?.let { Uri.parse(it) } ?: return@forEach
            if (uri !in persisted) return@forEach     // право отозвано — слот пуст
            slotUris[slot] = uri
            slotNames[slot] = prefs.getString("$STATE_NAME$slot", "") ?: ""
            slotSizes[slot] = prefs.getLong("$STATE_SIZE$slot", 0L)
        }
    }

    private fun saveSlots() {
        getSharedPreferences(PREFS_SLOTS, MODE_PRIVATE).edit().apply {
            putStringSet(PREFS_KEYS, slotUris.keys.map { it.toString() }.toSet())
            slotUris.forEach { (slot, uri) ->
                putString("$STATE_URI$slot", uri.toString())
                putString("$STATE_NAME$slot", slotNames[slot])
                putLong("$STATE_SIZE$slot", slotSizes[slot] ?: 0L)
            }
            apply()
        }
    }

    private fun handleUsbIntent(intent: Intent) {
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) onDeviceAttached()
    }

    private fun onDeviceAttached() {
        val device = usbSerial.findDevice() ?: return
        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        if (usbManager.hasPermission(device)) notifyJs("connected") else usbSerial.requestPermission(device)
    }

    // ─── Выбор файлов прошивки ────────────────────────────────────────────────

    override fun pick(slot: Int) {
        pendingSlot = slot
        runOnUiThread { picker.launch(arrayOf("*/*")) }
    }

    override fun uriOf(slot: Int): Uri? = slotUris[slot]
    override fun nameOf(slot: Int): String = slotNames[slot] ?: ""
    override fun sizeOf(slot: Int): Long = slotSizes[slot] ?: 0L

    private fun onFilePicked(uri: Uri?) {
        val slot = pendingSlot
        pendingSlot = -1
        if (uri == null || slot < 0) return

        // Пикер — отдельная активити, наша может быть уничтожена, пока он открыт.
        // Без persistable-права восстановленный из savedInstanceState URI будет
        // нечитаемым после пересоздания процесса.
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w("EspFlash", "no persistable permission for $uri", e)
        }

        var name = uri.lastPathSegment ?: "file.bin"
        var size = 0L
        // Отображаемое имя и размер живут в метаданных провайдера, а не в пути:
        // у SAF-URI lastPathSegment обычно вида "primary:Download/fw.bin".
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIdx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = it.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = it.getString(nameIdx)
                if (sizeIdx >= 0) size = it.getLong(sizeIdx)
            }
        }

        slotUris[slot] = uri
        slotNames[slot] = name
        slotSizes[slot] = size
        saveSlots()

        val payload = JSONObject().apply {
            put("slot", slot)
            put("name", name)
            put("size", size)
        }.toString()
        webView.post {
            webView.evaluateJavascript("window.__filePicked && window.__filePicked($payload)", null)
        }
    }

    // ─── WebView ──────────────────────────────────────────────────────────────

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            // Страница держит в localStorage раскладку разделов и язык: WebView
            // перезагружается при каждом пересоздании активити, а терять
            // набранные адреса из-за поворота экрана или пикера незачем.
            domStorageEnabled = true
        }
        webView.addJavascriptInterface(jsBridge, "Android")
        webView.webViewClient = WebViewClient()
        // Форвард JS-консоли в logcat (tag FlashLog) — полный esptool-трейс для
        // диагностики, экранный лог намеренно короче.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                Log.i("FlashLog", cm.message())
                return true
            }
        }
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbSerialManager.ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun notifyJs(event: String) {
        webView.post {
            webView.evaluateJavascript("window.__usbEvent && window.__usbEvent('$event')", null)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        usbSerial.disconnect()
        super.onDestroy()
    }
}
