package org.aprsdroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import org.aprsdroid.app.diagnostic.AppLog
import org.aprsdroid.app.notification.LiveUpdates
import org.aprsdroid.app.notification.ServiceLiveStatus
import org.aprsdroid.app.service.ForegroundServiceTypeResolver
import org.aprsdroid.app.service.promoteToForeground
import org.aprsdroid.app.ui.navigation.MainRoutes

class ServiceNotifier {
    companion object {
        const val SERVICE_NOTIFICATION: Int = 1

        @JvmStatic
        val instance = ServiceNotifier()
    }

    var callNotification: Int = SERVICE_NOTIFICATION + 1
    val callIdMap = mutableMapOf<String, Int>()

    private val channelSetupLock = Any()
    @Volatile
    private var channelsReady = false
    @Volatile
    private var lastStatus: String? = null
    @Volatile
    private var lastLiveStatus: ServiceLiveStatus? = null
    @Volatile
    private var lastLiveStatusNotifyTime = 0L
    private val LIVE_STATUS_MIN_INTERVAL_MS = 1000L

    internal fun currentLiveStatus(): ServiceLiveStatus? = lastLiveStatus

    fun setupChannels(ctx: Context) {
        if (channelsReady) return
        synchronized(channelSetupLock) {
            if (channelsReady) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel("status", ctx.getString(R.string.aprsservice), NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel("msg", ctx.getString(R.string.p_msg), NotificationManager.IMPORTANCE_DEFAULT)
            )
            channelsReady = true
        }
    }

    fun newNotificationBuilder(ctx: Context, channel: String): Notification.Builder =
        Notification.Builder(ctx, channel)

    fun newNotification(ctx: Context, status: String): Notification =
        newNotification(ctx, status, lastLiveStatus)

    private fun newNotification(ctx: Context, status: String, liveStatus: ServiceLiveStatus?): Notification {
        val i = Intent(ctx, APRSdroid::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val appname = ctx.resources.getString(R.string.app_name)
        val displayStatus = liveStatus?.detailText(ctx) ?: status
        val nb = newNotificationBuilder(ctx, "status")
            .setContentTitle(appname)
            .setContentText(displayStatus)
            .setContentIntent(PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE))
            .setSmallIcon(R.drawable.ic_stat_aprs)
            .setOngoing(true)
            .setShowWhen(false)
            .setColorized(false)

        if (LiveUpdates.isSupported() && LiveUpdates.isEnabled(ctx)) {
            nb.addExtras(
                Bundle().apply {
                    putBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                    putString(
                        NotificationCompat.EXTRA_SHORT_CRITICAL_TEXT,
                        liveStatus?.shortText(ctx) ?: ctx.getString(R.string.live_status_chip_aprs),
                    )
                }
            )
        }

        val stopIntent = AprsService.intent(ctx, AprsService.SERVICE_STOP)
        val stopPendingIntent = PendingIntent.getService(
            ctx, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val exitTitle = ctx.getString(R.string.notification_action_exit)

        try {
            val exitAction = Notification.Action.Builder(
                Icon.createWithResource(ctx, R.drawable.ic_action_clear),
                exitTitle,
                stopPendingIntent
            ).build()
            nb.addAction(exitAction)
        } catch (_: Exception) {}

        return nb.build()
    }

    fun getCallNumber(call: String): Int {
        return callIdMap.getOrPut(call) {
            val id = callNotification
            callNotification += 1
            id
        }
    }

    fun newMessageNotification(ctx: Service, call: String, message: String): Notification {
        val hubIntent = Intent(ctx, HubActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(HubActivity.EXTRA_START_DESTINATION, MainRoutes.MESSAGES)
        }
        val messageIntent = Intent(ctx, MessageActivity::class.java).apply {
            data = call.toUri()
        }
        val contentIntent = PendingIntent.getActivities(
            ctx,
            getCallNumber(call),
            arrayOf(hubIntent, messageIntent),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return newNotificationBuilder(ctx, "msg")
            .setContentTitle(call)
            .setContentText(message)
            .setContentIntent(contentIntent)
            .setSmallIcon(R.drawable.ic_stat_aprs)
            .setTicker("$call: $message")
            .setWhen(System.currentTimeMillis())
            .setAutoCancel(true)
            .build()
    }

    fun getNotificationMgr(ctx: Context): NotificationManager {
        return ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    fun notifyMessage(ctx: Service, call: String, message: String) {
        try {
            setupChannels(ctx)
            val n = newMessageNotification(ctx, call, message)
            getNotificationMgr(ctx).notify(getCallNumber(call), n)
        } catch (_: Exception) {}
    }

    fun cancelMessage(ctx: Context, call: String) {
        try {
            getNotificationMgr(ctx).cancel(getCallNumber(call))
        } catch (_: Exception) {}
    }

    fun notifyPosition(ctx: Service, status: String) {
        lastStatus = status
        try {
            setupChannels(ctx)
            val n = newNotification(ctx, status)
            getNotificationMgr(ctx).notify(SERVICE_NOTIFICATION, n)
        } catch (_: Exception) {}
    }

    internal fun updateLiveStatus(ctx: Context, liveStatus: ServiceLiveStatus) {
        lastLiveStatus = liveStatus
        if (!AprsService.running) return
        val now = System.currentTimeMillis()
        val isCritical = liveStatus.activity == org.aprsdroid.app.notification.LiveActivity.ERROR
        if (!isCritical && now - lastLiveStatusNotifyTime < LIVE_STATUS_MIN_INTERVAL_MS) {
            return
        }
        lastLiveStatusNotifyTime = now
        val status = lastStatus ?: ctx.getString(R.string.app_name)
        try {
            setupChannels(ctx)
            getNotificationMgr(ctx).notify(SERVICE_NOTIFICATION, newNotification(ctx, status))
        } catch (_: Exception) {}
    }

    internal fun start(
        ctx: AprsService,
        status: String,
        liveStatus: ServiceLiveStatus,
        onStarted: () -> Unit,
    ): Boolean = promoteToForeground(
            start = { fallback ->
                setupChannels(ctx)
                val type = if (fallback) ForegroundServiceTypeResolver.fallbackType()
                    else ForegroundServiceTypeResolver.resolve(ctx)
                ServiceCompat.startForeground(
                    ctx, SERVICE_NOTIFICATION, newNotification(ctx, status, liveStatus), type,
                )
            },
            onFailure = { fallback, error ->
                if (fallback) AppLog.e("ServiceNotifier", "foreground_service_start_failed", error = error)
                else AppLog.w("ServiceNotifier", "foreground_service_retry", error = error)
            },
            onStarted = {
                lastStatus = status
                lastLiveStatus = liveStatus
                onStarted()
            },
        )

    fun refresh(ctx: Context) {
        if (!AprsService.running) return
        val status = lastStatus ?: return
        try {
            setupChannels(ctx)
            getNotificationMgr(ctx).notify(SERVICE_NOTIFICATION, newNotification(ctx, status))
        } catch (_: Exception) {}
    }

    fun stop(ctx: Service) {
        try {
            ServiceCompat.stopForeground(ctx, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        lastStatus = null
        lastLiveStatus = null
    }
}
