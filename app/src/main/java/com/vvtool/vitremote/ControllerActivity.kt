package com.vvtool.vitremote

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Connects to another vitRemote phone by its LAN IP address on port 8080. */
class ControllerActivity : AppCompatActivity() {
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controller)
        val address = findViewById<EditText>(R.id.targetUrl)
        val web = findViewById<WebView>(R.id.controllerWeb)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()

        fun openTarget() {
            val host = address.text.toString().trim()
            val octets = host.split('.')
            val validIpv4 = octets.size == 4 && octets.all {
                val n = it.toIntOrNull()
                n != null && n in 0..255 && it == n.toString()
            }
            if (!validIpv4) {
                Toast.makeText(this, "Enter the target phone's IPv4 address only", Toast.LENGTH_LONG).show()
                return
            }
            if (host.startsWith("127.") || host in Prefs.localIps()) {
                Toast.makeText(this, "This is this phone's own IP address", Toast.LENGTH_LONG).show()
                return
            }
            web.loadUrl("http://$host:8080/")
        }
        findViewById<Button>(R.id.connectTarget).setOnClickListener { openTarget() }
        address.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_DONE) {
                openTarget(); true
            } else false
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    override fun onDestroy() {
        findViewById<WebView>(R.id.controllerWeb).apply {
            stopLoading(); loadUrl("about:blank"); clearHistory(); removeAllViews(); destroy()
        }
        super.onDestroy()
    }
}
