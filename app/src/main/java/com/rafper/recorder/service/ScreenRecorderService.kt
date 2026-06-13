package com.rafper.recorder.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.rafper.recorder.capture.ScreenRecorderController
import com.rafper.recorder.settings.RecorderSettings
import java.io.File
import java.util.concurrent.Executor

class ScreenRecorderService : Service(), ScreenRecorderController.Callbacks {
    private var controller: ScreenRecorderController? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private val directExecutor = Executor { it.run() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelfSafely()
            ACTION_START -> startRecording(intent)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        controller?.stop()
        unregisterThermalListener()
        super.onDestroy()
    }

    private fun startRecording(intent: Intent) {
        startAsForeground("Preparando gravação ultra leve")
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode == 0 || data == null) {
            stopSelfSafely()
            return
        }
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: run {
            stopSelfSafely()
            return
        }
        val settings = ScreenRecorderController.optimizedSettingsForDisplay(this)
        controller = ScreenRecorderController(this, projection, settings, this).also { it.start() }
        registerThermalListener()
    }

    private fun startAsForeground(text: String) {
        ensureChannel()
        val notification = notification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notification(text: String): Notification {
        val stopIntent = Intent(this, ScreenRecorderService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = android.app.PendingIntent.getService(
            this,
            8,
            stopIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("RafPer Recorder")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", stopPendingIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Screen recording", NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT >= 29) {
            val pm = getSystemService(PowerManager::class.java)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                if (status >= PowerManager.THERMAL_STATUS_SEVERE) controller?.notifyThermalWarning()
            }
            thermalListener = listener
            pm.addThermalStatusListener(directExecutor, listener)
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT >= 29) {
            val listener = thermalListener ?: return
            getSystemService(PowerManager::class.java).removeThermalStatusListener(listener)
            thermalListener = null
        }
    }

    private fun stopSelfSafely() {
        controller?.stop()
        controller = null
        unregisterThermalListener()
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onRecordingStarted(file: File, settings: RecorderSettings) {
        updateNotification("Gravando ${settings.width}x${settings.height}@${settings.targetFps}fps")
    }

    override fun onSettingsDowngraded(settings: RecorderSettings, reason: String) {
        updateNotification("Auto-tuning: ${settings.width}x${settings.height}, ${settings.bitRate / 1_000_000f} Mbps")
    }

    override fun onFatalError(error: Throwable) {
        updateNotification("Gravação encerrada para proteger o sistema")
    }

    override fun onRecordingStopped(file: File?) {
        updateNotification("Arquivo salvo")
    }

    companion object {
        const val ACTION_START = "com.rafper.recorder.START"
        const val ACTION_STOP = "com.rafper.recorder.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "rafper_recorder"
        private const val NOTIFICATION_ID = 7707

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, ScreenRecorderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
    }
}
