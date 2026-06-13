package com.rafper.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.rafper.recorder.service.ScreenRecorderService

class MainActivity : Activity() {
    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        status = TextView(this).apply {
            text = "RafPer Recorder: pipeline zero-copy MediaProjection → VirtualDisplay → MediaCodec."
            textSize = 16f
            setPadding(24, 24, 24, 24)
        }
        val start = Button(this).apply {
            text = "Iniciar gravação 50 FPS"
            setOnClickListener { requestCapture() }
        }
        val stop = Button(this).apply {
            text = "Parar"
            setOnClickListener { startService(Intent(this@MainActivity, ScreenRecorderService::class.java).setAction(ScreenRecorderService.ACTION_STOP)) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(start)
            addView(stop)
        })
    }

    private fun requestCapture() {
        status.text = "Aguardando permissão MediaProjection…"
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val serviceIntent = ScreenRecorderService.startIntent(this, resultCode, data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            status.text = "Gravação iniciada em ForegroundService."
        } else {
            status.text = "Permissão negada."
        }
    }

    companion object {
        private const val REQ_CAPTURE = 5010
    }
}
