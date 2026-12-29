package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.formatBytes
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.withContext

class ServiceNotification(private val status: MutableLiveData<Status>, private val service: Service) :
    BroadcastReceiver(),
    CommandClient.Handler {
    companion object {
        private const val notificationId = 1
        private const val notificationChannel = "service"
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        fun checkPermission(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                return true
            }
            return Application.notification.areNotificationsEnabled()
        }

        internal fun formatSpeedText(
            uplink: Long,
            downlink: Long,
            formatter: (Long) -> String = ::formatBytes,
        ): String = formatter(uplink) + "/s ↑\t" + formatter(downlink) + "/s ↓"
    }

    @OptIn(DelicateCoroutinesApi::class)
    private val commandClient =
        CommandClient(
            GlobalScope,
            CommandClient.ConnectionType.Status,
            this,
            localOnly = true,
            statusIntervalNs = 2L * 1000 * 1000 * 1000,
        )
    private var receiverRegistered = false

    private val notificationBuilderLock = Any()

    @Volatile
    private var lastStatusText: String? = null
    private var lastUplink: Long = -1L
    private var lastDownlink: Long = -1L
    private var closed = false

    @Volatile
    private var channelCreated = false

    private val notificationBuilder by lazy {
        NotificationCompat.Builder(service, notificationChannel).setShowWhen(false).setOngoing(true)
            .setContentTitle("NaraBox").setOnlyAlertOnce(true)
            .setSmallIcon(R.drawable.ic_menu)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    flags,
                ),
            )
            .setPriority(NotificationCompat.PRIORITY_LOW).apply {
                addAction(
                    NotificationCompat.Action.Builder(
                        0,
                        service.getText(R.string.stop),
                        PendingIntent.getBroadcast(
                            service,
                            0,
                            Intent(Action.SERVICE_CLOSE).setPackage(service.packageName),
                            flags,
                        ),
                    ).build(),
                )
            }
    }

    fun show(lastProfileName: String, @StringRes contentTextId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !channelCreated) {
            Application.notification.createNotificationChannel(
                NotificationChannel(
                    notificationChannel,
                    "Service Notifications",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
            channelCreated = true
        }
        synchronized(notificationBuilderLock) {
            closed = false
            lastStatusText = null
            lastUplink = -1L
            lastDownlink = -1L
            val notification = notificationBuilder
                .setContentTitle(lastProfileName.takeIf { it.isNotBlank() } ?: "NaraBox")
                .setContentText(service.getString(contentTextId))
                .build()
            service.startForeground(notificationId, notification)
        }
    }

    suspend fun start() {
        if (Settings.dynamicNotification && checkPermission()) {
            withContext(Dispatchers.Main) {
                synchronized(notificationBuilderLock) {
                    if (closed || status.value != Status.Started) {
                        return@withContext
                    }
                    registerReceiverLocked()
                    if (Application.powerManager.isInteractive) {
                        commandClient.connect()
                    }
                }
            }
        }
    }

    private fun registerReceiverLocked() {
        if (receiverRegistered) return
        ContextCompat.registerReceiver(
            service,
            this,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    override fun updateStatus(status: StatusMessage) {
        if (this.status.value != Status.Started) return
        val uplink = status.uplink
        val downlink = status.downlink
        synchronized(notificationBuilderLock) {
            if (closed || this.status.value != Status.Started) return
            // Fast-path: skip 2 JNI formatBytes() calls + String/Notification allocations on unchanged speeds.
            if (uplink == lastUplink && downlink == lastDownlink) return
            val content = formatSpeedText(uplink, downlink)
            lastUplink = uplink
            lastDownlink = downlink
            if (content == lastStatusText) return
            lastStatusText = content
            val notification = notificationBuilder.setContentText(content).build()
            Application.notificationManager.notify(notificationId, notification)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SCREEN_ON -> {
                synchronized(notificationBuilderLock) {
                    if (!closed && status.value == Status.Started) {
                        commandClient.connect()
                    }
                }
            }

            Intent.ACTION_SCREEN_OFF -> {
                synchronized(notificationBuilderLock) {
                    commandClient.disconnect()
                }
            }
        }
    }

    fun close() {
        val shouldUnregister: Boolean
        synchronized(notificationBuilderLock) {
            closed = true
            lastStatusText = null
            lastUplink = -1L
            lastDownlink = -1L
            commandClient.disconnect()
            shouldUnregister = receiverRegistered
            receiverRegistered = false
            ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
            Application.notificationManager.cancel(notificationId)
        }
        if (shouldUnregister) {
            runCatching { service.unregisterReceiver(this) }
        }
    }
}
