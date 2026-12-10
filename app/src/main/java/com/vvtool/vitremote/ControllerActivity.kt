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

/** Opens the target phone's authenticated vitRemote control page inside vitRemote. */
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
            val raw = address.text.toString().trim()
            val uri = android.net.Uri.parse(raw)
            if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ||
                uri.getQueryParameter("t").isNullOrBlank()) {
                Toast.makeText(this, "Paste the target phone's secure access link", Toast.LENGTH_LONG).show()
                return
            }
            web.loadUrl(raw)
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
