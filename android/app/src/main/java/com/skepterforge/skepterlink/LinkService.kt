package com.skepterforge.skepterlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.skepterforge.skepterlink.ancs.AncsManager
import com.skepterforge.skepterlink.store.LinkStore
import com.skepterforge.skepterlink.transport.LinkServer

/**
 * Foreground service: keeps the local HTTP server and the ANCS BLE
 * advertiser alive, and keeps ColorOS from killing them in the background.
 * The user is also guided to the battery-whitelist (Settings -> Battery ->
 * App battery management -> Skepter Link -> Allow background activity).
 */
class LinkService : Service() {

    companion object {
        const val ACTION_START = "com.skepterforge.skepterlink.START"
        const val ACTION_STOP = "com.skepterforge.skepterlink.STOP"
        const val CHANNEL_ID = "skepter_link_service"
        const val ANCS_CHANNEL_ID = "skepter_link_ancs"
        const val ALERT_CHANNEL_ID = "skepter_link_alerts"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, LinkService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LinkService::class.java).setAction(ACTION_STOP))
        }

        fun postAncsNotification(context: Context, appId: String, title: String, body: String, positive: String?, negative: String?) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannels(context, nm)
            val intent = Intent(context, MainActivity::class.java)
            val pi = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val text = buildString {
                append(body)
                if (positive != null || negative != null) {
                    append("\nActions: ")
                    append(listOfNotNull(positive, negative).joinToString(" / "))
                    append(" (ANCS only allows these two actions — no reply, no dismiss.)")
                }
            }
            val n = NotificationCompat.Builder(context, ANCS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(if (title.isBlank()) appId else "$appId: $title")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), n)
        }

        fun postAlert(context: Context, title: String, body: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannels(context, nm)
            val intent = Intent(context, MainActivity::class.java)
            val pi = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), n)
        }

        private fun ensureChannels(context: Context, nm: NotificationManager) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Skepter Link service", NotificationManager.IMPORTANCE_LOW))
            }
            if (nm.getNotificationChannel(ANCS_CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(ANCS_CHANNEL_ID, "iPhone notifications (ANCS)", NotificationManager.IMPORTANCE_DEFAULT))
            }
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL_ID, "Link alerts (files, SMS, ring)", NotificationManager.IMPORTANCE_HIGH))
            }
        }
    }

    private lateinit var store: LinkStore
    private lateinit var server: LinkServer
    private lateinit var ancs: AncsManager

    override fun onCreate() {
        super.onCreate()
        store = LinkStore(applicationContext)
        server = LinkServer(applicationContext, store)
        ancs = AncsManager(applicationContext, store)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannels(applicationContext, nm)
        server.onRing = {
            server.playRing(applicationContext)
            postAlert(applicationContext, "Ring request", "Your iPhone is ringing this phone.")
        }
        server.onClipboard = { text ->
            postAlert(applicationContext, "Clipboard received", text.take(200))
        }
        server.onLink = { url, _ ->
            postAlert(applicationContext, "Link received", url)
        }
        server.onNote = { text ->
            postAlert(applicationContext, "Note received", text.take(200))
        }
        server.onSms = { from, body ->
            postAlert(applicationContext, "SMS from $from (one-way)", body.take(200))
        }
        server.onFile = { name, size ->
            postAlert(applicationContext, "File received", "$name (${size / 1024} KB)")
        }
        ancs.onNotification = { appId, title, body, positive, negative ->
            postAncsNotification(applicationContext, appId, title, body, positive, negative)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ancs.stopAdvertising()
                ancs.disconnect()
                server.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val openIntent = Intent(this, MainActivity::class.java)
                val pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("Skepter Link is running")
                    .setContentText("Local server on port ${LinkServer.PORT} · ANCS advertiser on")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build()
                startForeground(NOTIFICATION_ID, notification)
                if (!server.isRunning) server.start()
                ancs.startAdvertising()
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
