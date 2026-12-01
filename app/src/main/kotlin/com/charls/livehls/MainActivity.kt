package com.charls.livehls

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.security.SecureRandom

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERMS = 10
        const val REQ_CAPTURE = 11
    }

    private lateinit var micBox: CheckBox
    private lateinit var internalBox: CheckBox
    private lateinit var linkText: TextView
    private var firstUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val topPad = (64 * density).toInt()

        val title = TextView(this)
        title.text = "livehls"
        title.textSize = 28f

        val hint = TextView(this)
        hint.text = "Streams your screen as a live HLS link for mpv / VLC on the same network."

        micBox = CheckBox(this)
        micBox.text = "Microphone"
        micBox.isChecked = true

        internalBox = CheckBox(this)
        internalBox.text = "Internal audio (what the phone plays)"
        internalBox.isChecked = true

        val start = Button(this)
        start.text = "Start streaming"
        start.setOnClickListener { startFlow() }

        val stop = Button(this)
        stop.text = "Stop"
        stop.setOnClickListener {
            stopService(Intent(this, StreamService::class.java))
            linkText.text = "Stopped."
            firstUrl = null
        }

        linkText = TextView(this)
        linkText.textSize = 16f
        linkText.setTextIsSelectable(true)

        val copy = Button(this)
        copy.text = "Copy link"
        copy.setOnClickListener {
            val url = firstUrl
            if (url == null) {
                Toast.makeText(this, "No link yet", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("livehls link", url))
                Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
            }
        }

        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(pad, topPad, pad, pad)
        layout.addView(title)
        layout.addView(hint)
        layout.addView(micBox)
        layout.addView(internalBox)
        layout.addView(start)
        layout.addView(stop)
        layout.addView(linkText)
        layout.addView(copy)
        setContentView(layout)
    }

    private fun startFlow() {
        val needAudio = micBox.isChecked || internalBox.isChecked
        val missing = ArrayList<String>()
        if (needAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isEmpty()) requestCapture() else requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) requestCapture() // if audio was denied, the service simply streams without it
    }

    private fun requestCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
            return
        }

        val token = newToken()
        val service = Intent(this, StreamService::class.java)
        service.putExtra(StreamService.EXTRA_RESULT_CODE, resultCode)
        service.putExtra(StreamService.EXTRA_DATA, data)
        service.putExtra(StreamService.EXTRA_TOKEN, token)
        service.putExtra(StreamService.EXTRA_MIC, micBox.isChecked)
        service.putExtra(StreamService.EXTRA_INTERNAL, internalBox.isChecked)
        startForegroundService(service)

        val links = Net.links(Config.PORT, token)
        firstUrl = links.firstOrNull()?.url
        linkText.text = if (links.isEmpty()) {
            "Streaming, but no network address found. Connect to Wi-Fi or turn on the hotspot."
        } else {
            "Open in mpv / VLC (wait about 5 seconds after starting):\n\n" +
                links.joinToString("\n\n") { "${it.iface}\n${it.url}" }
        }
    }

    private fun newToken(): String {
        val b = ByteArray(5)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}
