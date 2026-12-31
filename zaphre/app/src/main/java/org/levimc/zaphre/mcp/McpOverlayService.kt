package org.levimc.zaphre.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.levimc.zaphre.MainActivity
import org.levimc.zaphre.R
import kotlin.math.abs

/** Explicitly user-enabled floating controls; does not use accessibility or start at boot. */
class McpOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var wm: WindowManager
    private var view: LinearLayout? = null
    private lateinit var params: WindowManager.LayoutParams
    private var expanded = false
    private var ballDp = 56
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "close") { stopSelf(); return START_NOT_STICKY }
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (view != null) return START_NOT_STICKY
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("peta_overlay", "PETA floating controls", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val close = PendingIntent.getService(this, 7, Intent(this, McpOverlayService::class.java).setAction("close"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, "peta_overlay").setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("PETA floating controls on").setContentText("Tap to open PETA").setContentIntent(open)
            .setOngoing(true).addAction(0, "Close ball", close).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(71302, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(71302, notification)
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            ballDp = getSharedPreferences("peta_overlay", MODE_PRIVATE).getInt("size", 56).coerceIn(40, 88)
            params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = dp(8); y = dp(180) }
            view = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            wm.addView(view, params)
            render()
            scope.launch { LocalMcp.running.collectLatest { render() } }
            scope.launch { LocalMcp.pending.collectLatest { if (it != null) expanded = true; render() } }
        } catch (e: Exception) {
            Toast.makeText(this, "Floating controls unavailable: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setOnClickListener { action() }
    }
    private fun render() {
        val root = view ?: return
        root.removeAllViews()
        root.background = GradientDrawable().apply { setColor(Color.rgb(28, 34, 48)); cornerRadius = dp(18).toFloat() }
        val ball = TextView(this).apply {
            text = if (LocalMcp.running.value) "MCP\nON" else "MCP\nOFF"
            setTextColor(Color.WHITE); textSize = 11f; gravity = Gravity.CENTER
            contentDescription = "PETA MCP controls, drag to move, tap to open"
            background = GradientDrawable().apply { setColor(if (LocalMcp.running.value) Color.rgb(30, 125, 92) else Color.rgb(58, 92, 160)); shape = GradientDrawable.OVAL }
        }
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f; var moved = false
        ball.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = params.x; startY = params.y; touchX = event.rawX; touchY = event.rawY; moved = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX; val dy = event.rawY - touchY
                    if (abs(dx) + abs(dy) > dp(6)) moved = true
                    if (moved) { params.x = (startX + dx.toInt()).coerceAtLeast(0); params.y = (startY + dy.toInt()).coerceAtLeast(0); runCatching { wm.updateViewLayout(root, params) } }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!moved) { expanded = !expanded; render() }; true }
                else -> false
            }
        }
        root.addView(ball, LinearLayout.LayoutParams(dp(ballDp), dp(ballDp)))
        if (!expanded) return
        // Keep the expanded controls visible even when the ball was dragged near an edge.
        params.x = params.x.coerceAtMost((resources.displayMetrics.widthPixels - dp(290)).coerceAtLeast(0))
        params.y = params.y.coerceAtMost((resources.displayMetrics.heightPixels - dp(430)).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(root, params) }
        val menu = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(4), dp(6), dp(6)) }
        val menuScroll = ScrollView(this)
        menuScroll.addView(menu)
        root.addView(menuScroll, LinearLayout.LayoutParams(dp(280), dp(360)))
        menu.addView(button(if (LocalMcp.running.value) "Stop MCP" else "Start MCP") {
            runCatching {
                val service = Intent(this, McpForegroundService::class.java)
                if (LocalMcp.running.value) stopService(service) else ContextCompat.startForegroundService(this, service)
            }.onFailure { Toast.makeText(this, "MCP start failed: ${it.message}. Open PETA and start it there.", Toast.LENGTH_LONG).show() }
        })
        LocalMcp.pending.value?.let { pending ->
            menu.addView(TextView(this).apply { text = "Review tool request before approval:"; setTextColor(Color.WHITE) })
            val scroll = ScrollView(this)
            scroll.addView(TextView(this).apply { text = pending.command; setTextColor(Color.WHITE); setTextIsSelectable(false) })
            menu.addView(scroll, LinearLayout.LayoutParams(-1, dp(150)))
            menu.addView(button("Approve this request") { if (LocalMcp.pending.value?.id == pending.id) LocalMcp.decide(true) })
            menu.addView(button("Deny") { if (LocalMcp.pending.value?.id == pending.id) LocalMcp.decide(false) })
        }
        val sizes = LinearLayout(this)
        sizes.addView(button("−") { ballDp = (ballDp - 8).coerceAtLeast(40); saveSize(); render() })
        sizes.addView(button("+") { ballDp = (ballDp + 8).coerceAtMost(88); saveSize(); render() })
        sizes.addView(button("Open PETA") { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
        menu.addView(sizes)
        menu.addView(button("Close floating ball") { stopSelf() })
    }
    private fun saveSize() { getSharedPreferences("peta_overlay", MODE_PRIVATE).edit().putInt("size", ballDp).apply() }
    override fun onDestroy() { scope.cancel(); view?.let { runCatching { wm.removeView(it) } }; view = null; super.onDestroy() }
}
