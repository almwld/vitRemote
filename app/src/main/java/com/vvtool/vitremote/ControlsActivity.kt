package com.vvtool.vitremote

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

/** Compact control deck for the LG WING's lower secondary display. */
class ControlsActivity : AppCompatActivity() {
    private val closeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.getStringExtra("command") == "ui:close") finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controls)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(closeReceiver, android.content.IntentFilter(ControllerActivity.ACTION_REMOTE_CONTROL), RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(closeReceiver, android.content.IntentFilter(ControllerActivity.ACTION_REMOTE_CONTROL))
        val actions = mapOf(
            R.id.ctrlBack to "a:back",
            R.id.ctrlHome to "a:home",
            R.id.ctrlRecents to "a:recents",
            R.id.ctrlPower to "P",
            R.id.ctrlVolUp to "v:up",
            R.id.ctrlVolDown to "v:down",
            R.id.ctrlExpand to "ui:fullscreen"
        )
        actions.forEach { (id, command) ->
            findViewById<Button>(id).setOnClickListener {
                sendBroadcast(Intent(ControllerActivity.ACTION_REMOTE_CONTROL)
                    .setPackage(packageName).putExtra("command", command))
            }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(closeReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}
