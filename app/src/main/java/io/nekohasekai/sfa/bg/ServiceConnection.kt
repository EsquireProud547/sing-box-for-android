package io.nekohasekai.sfa.bg

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceDataStore
import io.nekohasekai.sfa.aidl.IService
import io.nekohasekai.sfa.aidl.IServiceCallback
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.SettingsKey
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.preference.OnPreferenceDataStoreChangeListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ServiceConnection(private val context: Context, callback: Callback, private val register: Boolean = true) :
    ServiceConnection,
    OnPreferenceDataStoreChangeListener {
    companion object {
        private const val TAG = "ServiceConnection"
    }

    private val callback = ServiceCallback(callback)
    private var service: IService? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var connectJob: Job? = null
    private var expectedServiceClassName: String? = null

    val status get() = runCatching { service?.status?.let { Status.values()[it] } }.getOrNull() ?: Status.Stopped

    fun connect() {
        connectJob?.cancel()
        connectJob = scope.launch {
            Settings.dataStore.initialize()
            Settings.dataStore.registerChangeListener(this@ServiceConnection)
            val serviceClass = Settings.serviceClass()
            expectedServiceClassName = serviceClass.name
            val intent = Intent(context, serviceClass).setAction(Action.SERVICE)
            context.bindService(intent, this@ServiceConnection, AppCompatActivity.BIND_AUTO_CREATE)
            Log.d(TAG, "request connect")
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        connectJob = null
        expectedServiceClassName = null
        Settings.dataStore.unregisterChangeListener(this)
        val prevService = service
        service = null
        if (prevService != null) {
            try {
                prevService.unregisterCallback(callback)
            } catch (_: RemoteException) {
            }
        }
        try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
        }
        Log.d(TAG, "request disconnect")
    }

    fun reconnect() {
        disconnect()
        connect()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != SettingsKey.SERVICE_MODE) return
        scope.launch {
            if (connectJob != null) reconnect()
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (connectJob == null || (expectedServiceClassName != null && name.className != expectedServiceClassName)) {
            Log.d(TAG, "ignoring stale service connection from ${name.className}")
            return
        }
        val service = IService.Stub.asInterface(binder)
        this.service = service
        try {
            if (register) service.registerCallback(callback)
            callback.onServiceStatusChanged(service.status)
        } catch (e: RemoteException) {
            Log.e(TAG, "initialize service connection", e)
        }
        Log.d(TAG, "service connected")
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        if (connectJob == null || (expectedServiceClassName != null && name != null && name.className != expectedServiceClassName)) {
            Log.d(TAG, "ignoring stale service disconnect from ${name?.className}")
            return
        }
        val prev = service
        service = null
        try {
            prev?.unregisterCallback(callback)
        } catch (e: RemoteException) {
            Log.e(TAG, "cleanup service connection", e)
        }
        callback.onServiceStatusChanged(Status.Stopped.ordinal)
        Log.d(TAG, "service disconnected")
    }

    override fun onBindingDied(name: ComponentName?) {
        if (connectJob == null || (expectedServiceClassName != null && name != null && name.className != expectedServiceClassName)) {
            Log.d(TAG, "ignoring stale service binding death from ${name?.className}")
            return
        }
        reconnect()
        Log.d(TAG, "service dead")
    }

    interface Callback {
        fun onServiceStatusChanged(status: Status)

        fun onServiceAlert(type: Alert, message: String?) {
        }
    }

    class ServiceCallback(private val callback: Callback) : IServiceCallback.Stub() {
        override fun onServiceStatusChanged(status: Int) {
            callback.onServiceStatusChanged(Status.values()[status])
        }

        override fun onServiceAlert(type: Int, message: String?) {
            callback.onServiceAlert(Alert.values()[type], message)
        }
    }
}
