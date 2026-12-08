package com.example.duru_hmi

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.example.duru_hmi.model.Heartbeat

/**
 * Foreground Service to maintain Robot connection and heartbeat
 * even when the app is in background or screen is off.
 * [장오토와 다름] 장오토는 0.5 s 마다 sw_bits·key_bits 를 한 메시지로 보냈다. 두루는 나눈다 (docs/DESIGN.md 5.1·6.4):
 *  - heartbeat 0.5 s (로봇은 10 s 동안 없으면 연결 끊김)
 *  - drive: 조이스틱이 원점이 아닌 동안 0.1 s 마다 (로봇은 0.35 s 끊기면 원점 = 속도 0). 바뀔 때는 화면이 바로 보낸다
 *  - jog: 인장/수축 버튼을 누르는 동안 0.1 s 마다 (로봇은 0.35 s 끊기면 멈춤). 누르고 뗄 때는 화면이 바로 보낸다
 */
class RobotConnectionService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val CHANNEL_ID = "RobotConnectionChannel"
    private val NOTIFICATION_ID = 1

    private var tick = 0L
    private val txRunnable = object : Runnable {
        override fun run() {
            tick++
            if (CommandState.keyBits != 0) SocketManager.sendDrive()
            if (CommandState.jogDir != 0) SocketManager.sendJog()
            if (tick % (Config.HEARTBEAT_PERIOD_MS / Config.DRIVE_PERIOD_MS) == 0L) SocketManager.send(Heartbeat())
            handler.postDelayed(this, Config.DRIVE_PERIOD_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, createNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, createNotification())
        }
        
        handler.removeCallbacks(txRunnable)
        handler.post(txRunnable)
        
        return START_STICKY
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // This is called when the user swipes away the app from recents
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(txRunnable)
        SocketManager.stop()
        CommandState.reset()
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Robot Connected")
            .setContentText("Maintaining active control session...")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "Robot Connection Service Channel",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }
}
