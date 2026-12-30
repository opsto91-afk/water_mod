package org.levimc.zaphre.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.levimc.zaphre.MainActivity
import org.levimc.zaphre.R

/** User-started bridge; never auto-start on boot. */
class McpForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("peta_mcp", "PETA MCP", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getService(this, 1, Intent(this, McpForegroundService::class.java).setAction("stop"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val note = NotificationCompat.Builder(this, "peta_mcp").setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("PETA MCP active").setContentText("Tap to review requests; localhost only")
                .setContentIntent(open).setOngoing(true).addAction(0, "Stop", stop).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(71301, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(71301, note)
            LocalMcp.start(applicationContext)
        } catch (e: Exception) {
            LocalMcp.error.value = "MCP failed to start: ${e.message}"
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { LocalMcp.stop(); super.onDestroy() }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf(startId) }
}
