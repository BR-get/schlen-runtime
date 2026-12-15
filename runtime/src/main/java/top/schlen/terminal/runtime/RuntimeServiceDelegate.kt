// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import top.schlen.terminal.ipc.IRuntimeService

class RuntimeServiceDelegate(private val service: Service) {
    private val binder = RuntimeServiceStub(service.application)

    fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        return Service.START_STICKY
    }

    fun onBind(intent: Intent?): IBinder = binder

    fun onDestroy() {
        binder.close()
    }

    private fun startAsForeground() {
        val channelId = "runtime_stub"
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Runtime", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification: Notification = NotificationCompat.Builder(service, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Schlen Runtime")
            .setContentText("Runtime service stub")
            .setOngoing(true)
            .build()
        service.startForeground(1, notification)
    }
}
