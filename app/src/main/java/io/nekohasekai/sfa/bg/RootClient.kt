package io.nekohasekai.sfa.bg

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object RootClient {
    init {
        // Must be non-throwing and idempotent: main shell may already be initialized.
        LibsuConfig.ensure()
    }

    private val _rootAvailable = MutableStateFlow<Boolean?>(null)
    val rootAvailable: StateFlow<Boolean?> = _rootAvailable

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected

    @Volatile
    private var service: IRootService? = null

    @Volatile
    private var connection: ServiceConnection? = null
    private val connectionMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun unbindOnMainThread(conn: ServiceConnection) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { RootService.unbind(conn) }
        } else {
            mainHandler.post {
                runCatching { RootService.unbind(conn) }
            }
        }
    }

    suspend fun checkRootAvailable(): Boolean {
        // Reuse an already-alive root shell instead of tearing it down on every service start,
        // which avoids unnecessary su respawns and disrupting concurrent LibsuConfig jobs.
        val cached = Shell.getCachedShell()
        if (cached != null && cached.isAlive && cached.isRoot) {
            _rootAvailable.value = true
            return true
        }
        if (cached != null) {
            withContext(Dispatchers.IO) {
                runCatching { cached.close() }
            }
        }
        return suspendCancellableCoroutine { continuation ->
            Shell.getShell { shell ->
                val available = shell.isRoot
                _rootAvailable.value = available
                if (continuation.isActive) {
                    continuation.resume(available)
                }
            }
        }
    }

    val rootDenied: Boolean
        get() = Shell.isAppGrantedRoot() == false

    suspend fun bindService(): IRootService = connectionMutex.withLock {
        service?.let { return it }

        if (rootDenied) {
            throw IOException("permission denied")
        }

        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val svc = IRootService.Stub.asInterface(binder)
                        service = svc
                        connection = this
                        _serviceConnected.value = true
                        if (continuation.isActive) {
                            continuation.resume(svc)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        service = null
                        connection = null
                        _serviceConnected.value = false
                    }
                }

                val intent = Intent(Application.application, RootServer::class.java)
                val task = RootService.bindOrTask(
                    intent,
                    ContextCompat.getMainExecutor(Application.application),
                    conn,
                )

                if (task == null) {
                    // Already connected, onServiceConnected will fire
                } else {
                    Shell.EXECUTOR.execute {
                        try {
                            val shell = Shell.getShell()
                            if (shell.isRoot) {
                                shell.execTask(task)
                            } else if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("permission denied"),
                                )
                            }
                        } catch (e: Exception) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(e)
                            }
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    unbindOnMainThread(conn)
                }
            }
        }
    }

    fun unbindService() {
        val conn = connection ?: return
        connection = null
        service = null
        _serviceConnected.value = false
        unbindOnMainThread(conn)
    }

    suspend fun getInstalledPackages(flags: Int): List<PackageInfo> {
        val userId = Process.myUserHandle().hashCode()
        val svc = bindService()
        return try {
            val slice = svc.getInstalledPackages(flags, userId)

            @Suppress("UNCHECKED_CAST")
            val list = slice.list as List<PackageInfo>
            list
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun registerNeighborTableCallback(callback: INeighborTableCallback) {
        val svc = bindService()
        try {
            svc.registerNeighborTableCallback(callback)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun lookupSFTPServer(): String {
        val svc = bindService()
        try {
            return svc.lookupSFTPServer()
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun openShellSession(
        user: String,
        command: String?,
        env: Array<String>,
        term: String?,
        rows: Int,
        cols: Int,
    ): IRootShellSession {
        val svc = bindService()
        try {
            return svc.openShellSession(user, command, env, term, rows, cols)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun openBridge(
        bridgeName: String,
        mtu: Int,
        inet4Port: String,
        inet6Port: String,
        ruleIndex: Int,
        routeTable: Int,
    ): IBridgeSession {
        val svc = bindService()
        try {
            return svc.openBridge(bridgeName, mtu, inet4Port, inet6Port, ruleIndex, routeTable)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun startAutoRedirect(options: ByteArray, handler: IAutoRedirectHandler): IAutoRedirectSession {
        val svc = bindService()
        try {
            return svc.startAutoRedirect(options, handler)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun unregisterNeighborTableCallback(callback: INeighborTableCallback) {
        try {
            service?.unregisterNeighborTableCallback(callback)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    private fun RemoteException.rethrowAsRuntime(): RuntimeException = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        rethrowFromSystemServer()
    } else {
        RuntimeException(this)
    }
}
