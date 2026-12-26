package io.nekohasekai.sfa.bg

import com.topjohnwu.superuser.Shell
import io.nekohasekai.sfa.BuildConfig

/**
 * Idempotent libsu bootstrap shared by RootClient and direct Shell callers.
 *
 * libsu forbids Shell.setDefaultBuilder() once its main shell is created/initializing
 * (throws IllegalStateException("The main shell was already created")). Calling it inside
 * RootClient.<clinit> therefore crashes the whole app with ExceptionInInitializerError
 * if any earlier code called Shell.cmd() directly. Route all direct shell executions
 * through here so builder flags (FLAG_MOUNT_MASTER, timeout) are applied before shell creation.
 */
object LibsuConfig {
    @Volatile
    private var configured = false

    fun ensure() {
        if (configured) return
        synchronized(this) {
            if (configured) return
            runCatching {
                Shell.enableVerboseLogging = BuildConfig.DEBUG
                Shell.setDefaultBuilder(
                    Shell.Builder.create()
                        .setFlags(Shell.FLAG_MOUNT_MASTER)
                        .setTimeout(10),
                )
            }
            configured = true
        }
    }

    fun job(vararg cmds: String): Shell.Job {
        ensure()
        return Shell.cmd(*cmds)
    }
}
