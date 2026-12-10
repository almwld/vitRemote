package com.vvtool.vitremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import androidx.appcompat.app.AppCompatActivity

class ControllerActivity : AppCompatActivity() {
    companion object {
        const val ACTION_REMOTE_CONTROL = "com.vvtool.vitremote.REMOTE_CONTROL"
        private const val REQ_BT = 4102
        private const val REQ_CAMERA = 4105
    }
    private lateinit var address: EditText
    private lateinit var web: WebView
    private lateinit var qrScanner: DecoratedBarcodeView
    private var qrScannerActive = false
    private val ui = Handler(Looper.getMainLooper())
    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val command = intent?.getStringExtra("command") ?: return
            if (command == "ui:close") { finish(); return }
            val js = if (command == "ui:fullscreen")
                "window.vitRemoteToggleFullscreen&&window.vitRemoteToggleFullscreen()"
            else "window.vitRemoteSend&&window.vitRemoteSend(" + org.json.JSONObject.quote(command) + ")"
            web.evaluateJavascript(js, null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controller)
        address = findViewById(R.id.targetUrl)
        web = findViewById(R.id.controllerWeb)
        qrScanner = findViewById(R.id.qrScanner)
        findViewById<Button>(R.id.scanQr).setOnClickListener { toggleQrScanner() }
        qrScanner.decodeContinuous(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult) {
                if (!qrScannerActive) return
                qrScannerActive = false
                qrScanner.pause()
                qrScanner.visibility = View.GONE
                findViewById<Button>(R.id.scanQr).text = "Scan target QR code"
                handleTargetQr(result.text)
            }
            override fun possibleResultPoints(resultPoints: List<ResultPoint>) = Unit
        })
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(controlReceiver, IntentFilter(ACTION_REMOTE_CONTROL), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(controlReceiver, IntentFilter(ACTION_REMOTE_CONTROL))
        findViewById<Button>(R.id.connectTarget).setOnClickListener { openIpTarget() }
        findViewById<Button>(R.id.connectBluetooth).setOnClickListener { choosePairedBluetoothTarget() }
        address.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_DONE) { openIpTarget(); true } else false
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (web.canGoBack()) web.goBack() else finish() }
        })
    }

    private fun prepareDisplayUrl(url: String): String {
        if (Build.VERSION.SDK_INT < 26) return url
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = dm.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON }
        if (display == null) return url
        try {
            findViewById<View>(R.id.controllerHeader).visibility = View.GONE
            findViewById<View>(R.id.ipConnectRow).visibility = View.GONE
            findViewById<View>(R.id.connectBluetooth).visibility = View.GONE
            findViewById<View>(R.id.controllerRoot).setPadding(0, 0, 0, 0)
            if (Build.VERSION.SDK_INT >= 30) {
                window.insetsController?.hide(WindowInsets.Type.systemBars())
                window.insetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            }
            startActivity(Intent(this, ControlsActivity::class.java),
                ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId).toBundle())
            return url + if (url.contains("?")) "&layout=display" else "?layout=display"
        } catch (_: Exception) {
            findViewById<View>(R.id.controllerHeader).visibility = View.VISIBLE
            findViewById<View>(R.id.ipConnectRow).visibility = View.VISIBLE
            findViewById<View>(R.id.connectBluetooth).visibility = View.VISIBLE
            findViewById<View>(R.id.controllerRoot).setPadding(12, 12, 12, 12)
            if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.systemBars())
            else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = 0
            }
            Toast.makeText(this, "Using single-screen controller", Toast.LENGTH_SHORT).show()
            return url
        }
    }


    private fun toggleQrScanner() {
        if (qrScanner.visibility == View.VISIBLE) {
            qrScannerActive = false
            qrScanner.pause()
            qrScanner.visibility = View.GONE
            findViewById<Button>(R.id.scanQr).text = "Scan target QR code"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        qrScanner.visibility = View.VISIBLE
        qrScannerActive = true
        findViewById<Button>(R.id.scanQr).text = "Close scanner"
        qrScanner.resume()
    }

    private fun handleTargetQr(raw: String) {
        try {
            val uri = Uri.parse(raw)
            val host = uri.getQueryParameter("host") ?: throw IllegalArgumentException()
            val port = uri.getQueryParameter("port")?.toIntOrNull()
            val octets = host.split('.')
            val validIp = octets.size == 4 && octets.all {
                val n = it.toIntOrNull()
                n != null && n in 0..255 && it == n.toString()
            }
            if (uri.scheme != "vitremote" || uri.host != "connect" || port != 8080 || !validIp) {
                throw IllegalArgumentException()
            }
            address.setText(host)
            openIpTarget()
        } catch (_: Exception) {
            Toast.makeText(this, "Invalid vitRemote QR code. Scan the code shown on the target phone.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (qrScannerActive && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            qrScanner.resume()
        }
    }

    override fun onPause() {
        if (::qrScanner.isInitialized) qrScanner.pause()
        super.onPause()
    }

    private fun launchNativeViewer(url: String) {\n        val prepared = prepareDisplayUrl(url)\n        startActivity(Intent(this, NativeRemoteViewerActivity::class.java).putExtra("url", prepared))\n    }\n\n    private fun openIpTarget() {
        val host = address.text.toString().trim()
        val octets = host.split('.')
        val valid = octets.size == 4 && octets.all { val n = it.toIntOrNull(); n != null && n in 0..255 && it == n.toString() }
        if (!valid) { Toast.makeText(this, "Enter the target phone's IPv4 address only", Toast.LENGTH_LONG).show(); return }
        if (host.startsWith("127.") || host in Prefs.localIps()) {
            Toast.makeText(this, "This is this phone's own IP address", Toast.LENGTH_LONG).show(); return
        }
        launchNativeViewer("http://" + host + ":8080/")
    }

    private fun choosePairedBluetoothTarget() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT); return
        }
        showPairedDevices()
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevices() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { Toast.makeText(this, "Bluetooth is unavailable", Toast.LENGTH_LONG).show(); return }
        if (!adapter.isEnabled) { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT); return }
        val devices = adapter.bondedDevices.sortedBy { it.name ?: it.address }
        if (devices.isEmpty()) {
            Toast.makeText(this, "Pair the target phone in Android Bluetooth settings first", Toast.LENGTH_LONG).show()
            startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)); return
        }
        val labels = devices.map { (it.name ?: "Bluetooth device") + " · " + it.address }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Choose paired target phone").setItems(labels) { _, which ->
            BluetoothTunnelService.startClient(this, devices[which].address)
            ui.postDelayed({ launchNativeViewer("http://127.0.0.1:" + BluetoothTunnelService.LOCAL_PORT + "/") }, 1200)
        }.setNegativeButton("Cancel", null).show()
    }

    @Deprecated("Legacy Bluetooth enable result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT && resultCode == RESULT_OK) showPairedDevices()
    }
    @Deprecated("Legacy runtime permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) toggleQrScanner()
            else Toast.makeText(this, "Camera permission is needed to scan the target QR code", Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == REQ_BT && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) showPairedDevices()
        else if (requestCode == REQ_BT) Toast.makeText(this, "Bluetooth permission is required", Toast.LENGTH_LONG).show()
    }
    override fun onDestroy() {
        try { unregisterReceiver(controlReceiver) } catch (_: Exception) {}
        sendBroadcast(Intent(ACTION_REMOTE_CONTROL).setPackage(packageName).putExtra("command", "ui:close"))
        web.apply { stopLoading(); loadUrl("about:blank"); clearHistory(); removeAllViews(); destroy() }
        super.onDestroy()
    }
}
