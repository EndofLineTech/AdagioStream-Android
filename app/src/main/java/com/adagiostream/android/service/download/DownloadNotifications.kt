package com.adagiostream.android.service.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.adagiostream.android.R

private const val DOWNLOADS_CHANNEL_ID = "downloads"

/**
 * dataSync foreground notification shared by the Navidrome and Audiobookshelf
 * download drainers (beads_adagio-acq, beads_adagio-250). The type must match
 * SystemForegroundService's `foregroundServiceType="dataSync"` in the manifest.
 */
internal fun downloadForegroundInfo(
    context: Context,
    notificationId: Int,
    title: String,
    text: String,
): ForegroundInfo {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(DOWNLOADS_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(DOWNLOADS_CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }
    val notification = NotificationCompat.Builder(context, DOWNLOADS_CHANNEL_ID)
        .setContentTitle(title)
        .setContentText(text)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
        ForegroundInfo(notificationId, notification)
    }
}
