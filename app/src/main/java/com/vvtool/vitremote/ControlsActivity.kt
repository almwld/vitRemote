package com.vvtool.vitremote

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

/** Compact control deck for the LG WING's lower secondary display. */
class ControlsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_controls)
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
}
