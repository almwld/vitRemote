package com.vvtool.vitremote

import android.app.ActivityOptions
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.graphics.Point
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Display diagnostics and LG WING dual-screen launcher.
 * The secondary display is enumerated independently from the primary screen.
 */
class DualScreenActivity : AppCompatActivity() {
    private lateinit var summary: TextView
    private lateinit var displayList: LinearLayout
    private lateinit var openDeck: Button
    private var secondaryDisplayId: Int? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDisplays()
        override fun onDisplayRemoved(displayId: Int) = refreshDisplays()
        override fun onDisplayChanged(displayId: Int) = refreshDisplays()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Dual-screen mirror"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
            setBackgroundColor(0xFF101B22.toInt())
        }
        val heading = TextView(this).apply {
            text = "vitRemote · Dual Screen"
            textSize = 23f
            setTextColor(0xFFEAF4F6.toInt())
        }
        summary = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFB8CBD1.toInt())
            setPadding(0, 12, 0, 16)
        }
        val refresh = Button(this).apply {
            text = "Refresh display detection"
            setOnClickListener { refreshDisplays() }
        }
        displayList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        openDeck = Button(this).apply {
            text = "Open control deck on secondary display"
            isEnabled = false
            setOnClickListener { launchDeck() }
        }
        val note = TextView(this).apply {
            text = "Important: Android currently streams the primary display through MediaProjection. This screen detects the LG WING secondary display separately and can place the control deck there. Sending the secondary display's pixels to the remote viewer requires a separate per-display capture/transport path; it is not the same as the primary stream."
            textSize = 13f
            setTextColor(0xFFFFD18A.toInt())
            setPadding(0, 18, 0, 0)
        }
        root.addView(heading)
        root.addView(summary)
        root.addView(refresh)
        root.addView(displayList, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(openDeck)
        root.addView(note)
        setContentView(ScrollView(this).apply { addView(root) })
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        dm.registerDisplayListener(displayListener, null)
        refreshDisplays()
    }

    private fun refreshDisplays() {
        if (!::displayList.isInitialized) return
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val displays = dm.displays.sortedBy { if (it.displayId == Display.DEFAULT_DISPLAY) 0 else it.displayId }
        val secondary = displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON }
        secondaryDisplayId = secondary?.displayId
        summary.text = if (secondary == null) {
            "No active secondary display detected. Connect/enable the LG WING Dual Screen accessory, then refresh."
        } else {
            "Secondary display detected · ID ${secondary.displayId}. The control deck can be opened there."
        }
        displayList.removeAllViews()
        displays.forEach { d ->
            val size = Point()
            @Suppress("DEPRECATION")
            d.getRealSize(size)
            val role = if (d.displayId == Display.DEFAULT_DISPLAY) "PRIMARY DISPLAY" else "SECONDARY / EXTERNAL DISPLAY"
            val card = TextView(this).apply {
                text = "${role}\n${d.name}\nDisplay ID: ${d.displayId} · ${size.x} × ${size.y}\nState: ${if (d.state == Display.STATE_ON) "ON" else "OFF"} · Flags: ${d.flags}"
                textSize = 14f
                setTextColor(0xFFEAF4F6.toInt())
                setPadding(16, 18, 16, 18)
                setBackgroundColor(if (d.displayId == Display.DEFAULT_DISPLAY) 0xFF18343B.toInt() else 0xFF24313A.toInt())
            }
            val lp = LinearLayout.LayoutParams(-1, -2)
            lp.bottomMargin = 12
            displayList.addView(card, lp)
        }
        openDeck.isEnabled = secondary != null
    }

    private fun launchDeck() {
        val id = secondaryDisplayId ?: return
        try {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle()
            startActivity(Intent(this, ControlsActivity::class.java), options)
        } catch (e: Exception) {
            summary.text = "Could not open the control deck on display $id: ${e.message}"
        }
    }

    override fun onDestroy() {
        try { (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        super.onDestroy()
    }
}
