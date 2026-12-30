package app.ryadom

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Держит соединение с семейным сервером, пока приложение закрыто. Благодаря этому звонки и сообщения
 * приходят без Firebase и на телефонах без сервисов Google.
 */
class ConnectionService : Service() {
    private val model get() = (application as RyadomApplication).model
    private var work: Job? = null
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { model.scope.launch { runCatching { model.connect(); model.keepMedia() } } }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, Notices.ID_LINK, model.notices.link("Готово принимать звонки и сообщения"),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
            running = this
        } catch (e: Exception) {
            // Система не разрешила запуск из фона: соединение вернётся при следующем открытии приложения.
            Log.w(AppModel.TAG, "служба соединения", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!model.vault.has("session") || model.crashes.isLooping) { // вышли, пока служба запускалась, или ждём решения человека после сбоев
            stopSelf()
            return START_NOT_STICKY
        }
        WakeReceiver.schedule(this)
        if (work?.isActive != true) work = model.scope.launch { runCatching { model.connect() }.onFailure { Log.w(AppModel.TAG, "соединение", it) } }
        return START_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private var running: ConnectionService? = null

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java)) }
                .onFailure { Log.w(AppModel.TAG, "запуск службы", it) }
        }

        fun stop(context: Context) {
            WakeReceiver.cancel(context)
            running?.stopSelf()
        }
    }
}

/**
 * Просыпается после включения телефона, после обновления приложения и раз в десять минут:
 * в глубоком сне система может молча оборвать соединение.
 */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val model = (context.applicationContext as RyadomApplication).model
        if (!model.vault.has("session") || model.crashes.isLooping) return
        Wake.hold(context, 20_000)
        ConnectionService.start(context)
        schedule(context)
        model.scope.launch { model.refresh() }
    }

    companion object {
        private fun pending(context: Context) = PendingIntent.getBroadcast(context, 0, Intent(context, WakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)

        fun schedule(context: Context) = context.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 10 * 60_000, pending(context))

        fun cancel(context: Context) = context.getSystemService(AlarmManager::class.java).cancel(pending(context))
    }
}

object Wake {
    /** Не даёт процессору уснуть указанное время. */
    fun hold(context: Context, millis: Long) = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ryadom:event").acquire(millis)
}
