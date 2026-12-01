package com.ketch.internal.notification

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.ketch.NotificationConfig
import com.ketch.internal.utils.DownloadConst
import com.ketch.internal.utils.NotificationConst
import com.ketch.internal.utils.TextUtil
import com.ketch.internal.utils.WorkUtil.removeNotification
import java.io.File

/**
 * Download notification manager: Responsible for showing the in progress notification for each downloads.
 * Whenever the download is cancelled or paused or failed (terminating state), WorkManager cancels the
 * ongoing notification and this class sends the broadcast to show terminating state notifications.
 *
 * Notification ID = Download request ID for each download.
 *
 * @property context Application context
 * @property notificationConfig [NotificationConfig]
 * @property requestId Unique ID for current download
 * @property fileName File name of the download
 * @constructor Create empty Download notification manager
 */
internal class DownloadNotificationManager(
    private val context: Context,
    private val notificationConfig: NotificationConfig,
    private val requestId: Int,
    private val fileName: String,
    private val largeIconPath: String? = null,
    private val largeIconFallbackResId: Int = 0
) {

    // Best-effort poster: decoded once per manager, then reused for every update.
    // Missing/unreadable file falls back to the app-provided drawable, and if that
    // is also unavailable we simply show no large icon (never an error).
    private val largeIconBitmap: Bitmap? by lazy { decodeLargeIcon() }

    private var foregroundInfo: ForegroundInfo? = null
    private val notificationBuilder =
        NotificationCompat.Builder(context, NotificationConst.NOTIFICATION_CHANNEL_ID)
    private val notificationId = requestId // notification id is same as request id

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel()
        }
    }

    /** Poster file first, then the app-provided fallback drawable, else null. */
    private fun decodeLargeIcon(): Bitmap? = runCatching {
        val path = largeIconPath?.takeIf { it.isNotBlank() }
        if (path != null && File(path).exists() && File(path).length() > 0L) {
            decodeScaled { opts -> BitmapFactory.decodeFile(path, opts) }?.let { return@runCatching it }
        }
        if (largeIconFallbackResId != 0) {
            decodeScaled { opts ->
                BitmapFactory.decodeResource(context.resources, largeIconFallbackResId, opts)
            }
        } else {
            null
        }
    }.getOrNull()

    /** Decodes a downscaled bitmap (keeps notification memory small). */
    private fun decodeScaled(decoder: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decoder(bounds)
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > 256) sample *= 2
            decoder(BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    /**
     * Send update notification: Shows the current in progress download notification, which cannot be dismissed
     *
     * @param progress current download progress
     * @param speedInBPerMs current download speed in byte per second
     * @param length current length of download file in bytes
     * @param update Boolean to check if showing notification for first time of updating it
     * @return ForegroundInfo to be set in Worker
     */
    fun sendUpdateNotification(
        progress: Int = 0,
        speedInBPerMs: Float = 0F,
        length: Long = 0L,
        update: Boolean = false
    ): ForegroundInfo? {
        // Android 16+ (API 36): build a progress-centric "Live Update" notification.
        // Reflection keeps this library compiling on compileSdk 34, and any failure
        // (older device / OEM quirk) silently falls through to the legacy notification.
        if (Build.VERSION.SDK_INT >= 36) {
            runCatching { buildLiveUpdateForegroundInfo(progress, speedInBPerMs, length) }
                .getOrNull()
                ?.let { return it }
        }
        if (update) {

            var nb = notificationBuilder
                .setProgress(DownloadConst.MAX_VALUE_PROGRESS, progress, if (length == 0L) true else false)

            if (length != 0L) {
                nb = nb.setContentText(
                    percentRichText(progress, setContentTextNotification(speedInBPerMs, progress, length))
                ).setSubText("$progress%")
            }

            largeIconBitmap?.let { nb = nb.setLargeIcon(it) }

            foregroundInfo = ForegroundInfo(
                notificationId,
                nb.build(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            )
        } else {
            // Remove any previous notification
            removeNotification(context, requestId) // In progress notification
            removeNotification(context, requestId + 1) // Cancelled, Paused, Failed, Success notification

            // Open Application (Send the unique download request id in intent)
            val intentOpen = context.packageManager.getLaunchIntentForPackage(context.packageName)
            intentOpen?.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            intentOpen?.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
            val pendingIntentOpen =
                PendingIntent.getActivity(
                    context.applicationContext,
                    notificationId,
                    intentOpen,
                    PendingIntent.FLAG_IMMUTABLE
                )

            // Dismiss Notification
            val intentDismiss = Intent(context, NotificationReceiver::class.java).apply {
                action = NotificationConst.ACTION_NOTIFICATION_DISMISSED
            }
            intentDismiss.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
            val pendingIntentDismiss = PendingIntent.getBroadcast(
                context.applicationContext,
                notificationId,
                intentDismiss,
                PendingIntent.FLAG_IMMUTABLE
            )

            // Pause Notification
            val intentPause = Intent(context, NotificationReceiver::class.java).apply {
                action = NotificationConst.ACTION_NOTIFICATION_PAUSE_CLICK
            }
            intentPause.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
            intentPause.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
            val pendingIntentPause = PendingIntent.getBroadcast(
                context.applicationContext,
                notificationId,
                intentPause,
                PendingIntent.FLAG_IMMUTABLE
            )

            // Cancel Notification
            val intentCancel = Intent(context, NotificationReceiver::class.java).apply {
                action = NotificationConst.ACTION_NOTIFICATION_CANCEL_CLICK
            }
            intentCancel.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
            intentCancel.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
            val pendingIntentCancel = PendingIntent.getBroadcast(
                context.applicationContext,
                notificationId,
                intentCancel,
                PendingIntent.FLAG_IMMUTABLE
            )

            var nb = notificationBuilder
                .setSmallIcon(notificationConfig.smallIcon)
                .setContentTitle("Downloading $fileName")
                .setContentIntent(pendingIntentOpen)
                .setProgress(DownloadConst.MAX_VALUE_PROGRESS, progress, if (length == 0L) true else false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)

            if (length != 0L) {
                nb = nb.addAction(-1, NotificationConst.PAUSE_BUTTON_TEXT, pendingIntentPause)
            }

            largeIconBitmap?.let { nb = nb.setLargeIcon(it) }

            foregroundInfo = ForegroundInfo(
                notificationId,
                nb.addAction(-1, NotificationConst.CANCEL_BUTTON_TEXT, pendingIntentCancel)
                    .setDeleteIntent(pendingIntentDismiss)
                    .build(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            )
        }
        return foregroundInfo
    }

    /**
     * Android 16+ Live Update notification built with the framework
     * [Notification.ProgressStyle] (created reflectively so the library keeps
     * compiling on an older compileSdk). Callers must gate on SDK_INT >= 36.
     */
    @RequiresApi(36)
    private fun buildLiveUpdateForegroundInfo(
        progress: Int,
        speedInBPerMs: Float,
        length: Long
    ): ForegroundInfo {
        // Open Application (unique download request id in intent)
        val intentOpen = context.packageManager.getLaunchIntentForPackage(context.packageName)
        intentOpen?.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        intentOpen?.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
        val pendingIntentOpen = PendingIntent.getActivity(
            context.applicationContext,
            notificationId,
            intentOpen,
            PendingIntent.FLAG_IMMUTABLE
        )

        // Dismiss
        val intentDismiss = Intent(context, NotificationReceiver::class.java).apply {
            action = NotificationConst.ACTION_NOTIFICATION_DISMISSED
        }
        intentDismiss.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
        val pendingIntentDismiss = PendingIntent.getBroadcast(
            context.applicationContext,
            notificationId,
            intentDismiss,
            PendingIntent.FLAG_IMMUTABLE
        )

        // Pause
        val intentPause = Intent(context, NotificationReceiver::class.java).apply {
            action = NotificationConst.ACTION_NOTIFICATION_PAUSE_CLICK
        }
        intentPause.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
        intentPause.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
        val pendingIntentPause = PendingIntent.getBroadcast(
            context.applicationContext,
            notificationId,
            intentPause,
            PendingIntent.FLAG_IMMUTABLE
        )

        // Cancel
        val intentCancel = Intent(context, NotificationReceiver::class.java).apply {
            action = NotificationConst.ACTION_NOTIFICATION_CANCEL_CLICK
        }
        intentCancel.putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
        intentCancel.putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
        val pendingIntentCancel = PendingIntent.getBroadcast(
            context.applicationContext,
            notificationId,
            intentCancel,
            PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(context, NotificationConst.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(notificationConfig.smallIcon)
            .setContentTitle("Downloading $fileName")
            .setContentIntent(pendingIntentOpen)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        if (length != 0L) {
            builder
                .setContentText(percentRichText(progress, setContentTextNotification(speedInBPerMs, progress, length)))
                .setSubText("$progress%")
                .addAction(-1, NotificationConst.PAUSE_BUTTON_TEXT, pendingIntentPause)
        }
        largeIconBitmap?.let { builder.setLargeIcon(it) }

        builder
            .addAction(-1, NotificationConst.CANCEL_BUTTON_TEXT, pendingIntentCancel)
            .setDeleteIntent(pendingIntentDismiss)
            .setStyle(buildProgressStyle(progress, indeterminate = length == 0L))

        // Request promoted ("Live Update") treatment. Non-runtime permission is
        // declared in the library manifest; user can still disable it in Settings.
        runCatching {
            builder.javaClass
                .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                .invoke(builder, true)
        }
        // Status-bar chip text (e.g. "42%").
        if (length != 0L) {
            runCatching {
                builder.javaClass
                    .getMethod("setShortCriticalText", CharSequence::class.java)
                    .invoke(builder, "$progress%")
            }
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        return ForegroundInfo(notificationId, builder.build(), type)
    }

    /**
     * Builds a [Notification.ProgressStyle] reflectively (API 36). Without explicit
     * segments the bar defaults to a single 0..100 track, matching our percentage.
     */
    private fun buildProgressStyle(progress: Int, indeterminate: Boolean): Notification.Style {
        val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
        val style = styleClass.getDeclaredConstructor().newInstance()
        styleClass
            .getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType)
            .invoke(style, false)
        if (indeterminate) {
            styleClass
                .getMethod("setProgressIndeterminate", Boolean::class.javaPrimitiveType)
                .invoke(style, true)
        } else {
            styleClass
                .getMethod("setProgress", Int::class.javaPrimitiveType)
                .invoke(style, progress)
        }
        return style as Notification.Style
    }

    /**
     * Set content text notification
     *
     * @param speedInBPerMs speed in byte per second of download
     * @param progress current progress of download
     * @param length total size of progress
     * @return Return the text to be displayed on in-progress download notification
     */
    /**
     * Prefixes the visible content text with the percentage. `subText` is not
     * rendered on several notification layouts (incl. Android 16 progress cards),
     * so the percentage must live in the content line to always be visible.
     */
    private fun percentRichText(progress: Int, details: String): String =
        if (details.isBlank()) "$progress%" else "$progress% · $details"

    private fun setContentTextNotification(
        speedInBPerMs: Float,
        progress: Int,
        length: Long
    ): String {
        val timeLeftText = TextUtil.getTimeLeftText(speedInBPerMs, progress, length)
        val speedText = TextUtil.getSpeedText(speedInBPerMs)
        val lengthText = TextUtil.getTotalLengthText(length)

        val parts = mutableListOf<String>()

        if (notificationConfig.showTime && timeLeftText.isNotEmpty()) {
            parts.add(timeLeftText)
        }

        if (notificationConfig.showSpeed && speedText.isNotEmpty()) {
            parts.add(speedText)
        }

        if (notificationConfig.showSize && lengthText.isNotEmpty()) {
            parts.add(lengthText)
        }

        return parts.joinToString(", ")
    }

    /**
     * Send broadcast to show download success notification
     *
     * @param totalLength
     */
    fun sendDownloadSuccessNotification(totalLength: Long) {
        context.applicationContext.sendBroadcast(
            Intent(context, NotificationReceiver::class.java).apply {
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_NAME,
                    notificationConfig.channelName
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_IMPORTANCE,
                    notificationConfig.importance
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_DESCRIPTION,
                    notificationConfig.channelDescription
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_SMALL_ICON,
                    notificationConfig.smallIcon
                )
                putExtra(DownloadConst.KEY_FILE_NAME, fileName)
                putExtra(DownloadConst.KEY_LARGE_ICON_PATH, largeIconPath)
                putExtra(DownloadConst.KEY_LARGE_ICON_FALLBACK_RES, largeIconFallbackResId)
                putExtra(DownloadConst.KEY_LENGTH, totalLength)
                putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
                putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
                action = NotificationConst.ACTION_DOWNLOAD_COMPLETED
            }
        )
    }

    /**
     * Send broadcast to show download failed notification
     *
     * @param currentProgress current download progress
     */
    fun sendDownloadFailedNotification(currentProgress: Int) {
        context.applicationContext.sendBroadcast(
            Intent(context, NotificationReceiver::class.java).apply {
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_NAME,
                    notificationConfig.channelName
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_IMPORTANCE,
                    notificationConfig.importance
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_DESCRIPTION,
                    notificationConfig.channelDescription
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_SMALL_ICON,
                    notificationConfig.smallIcon
                )
                putExtra(DownloadConst.KEY_FILE_NAME, fileName)
                putExtra(DownloadConst.KEY_LARGE_ICON_PATH, largeIconPath)
                putExtra(DownloadConst.KEY_LARGE_ICON_FALLBACK_RES, largeIconFallbackResId)
                putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
                putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
                putExtra(DownloadConst.KEY_PROGRESS, currentProgress)
                action = NotificationConst.ACTION_DOWNLOAD_FAILED
            }
        )
    }

    /**
     * Send broadcast to show download cancelled notification
     *
     */
    fun sendDownloadCancelledNotification() {
        context.applicationContext.sendBroadcast(
            Intent(context, NotificationReceiver::class.java).apply {
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_NAME,
                    notificationConfig.channelName
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_IMPORTANCE,
                    notificationConfig.importance
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_DESCRIPTION,
                    notificationConfig.channelDescription
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_SMALL_ICON,
                    notificationConfig.smallIcon
                )
                putExtra(DownloadConst.KEY_FILE_NAME, fileName)
                putExtra(DownloadConst.KEY_LARGE_ICON_PATH, largeIconPath)
                putExtra(DownloadConst.KEY_LARGE_ICON_FALLBACK_RES, largeIconFallbackResId)
                putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
                putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
                action = NotificationConst.ACTION_DOWNLOAD_CANCELLED
            }
        )
    }

    /**
     * Send broadcast to show download paused notification
     *
     * @param currentProgress current download progress
     */
    fun sendDownloadPausedNotification(currentProgress: Int) {
        context.applicationContext.sendBroadcast(
            Intent(context, NotificationReceiver::class.java).apply {
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_NAME,
                    notificationConfig.channelName
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_IMPORTANCE,
                    notificationConfig.importance
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_CHANNEL_DESCRIPTION,
                    notificationConfig.channelDescription
                )
                putExtra(
                    NotificationConst.KEY_NOTIFICATION_SMALL_ICON,
                    notificationConfig.smallIcon
                )
                putExtra(DownloadConst.KEY_FILE_NAME, fileName)
                putExtra(DownloadConst.KEY_LARGE_ICON_PATH, largeIconPath)
                putExtra(DownloadConst.KEY_LARGE_ICON_FALLBACK_RES, largeIconFallbackResId)
                putExtra(DownloadConst.KEY_PROGRESS, currentProgress)
                putExtra(DownloadConst.KEY_REQUEST_ID, requestId)
                putExtra(NotificationConst.KEY_NOTIFICATION_ID, notificationId)
                action = NotificationConst.ACTION_DOWNLOAD_PAUSED
            }
        )
    }

    /**
     * Create notification channel for File downloads
     *
     */
    @SuppressLint("WrongConstant")
    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NotificationConst.NOTIFICATION_CHANNEL_ID,
            notificationConfig.channelName,
            notificationConfig.importance
        )
        channel.description = notificationConfig.channelDescription
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

}
