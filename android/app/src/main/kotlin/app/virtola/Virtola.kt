package app.virtola

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** Process-wide runtime objects, so background work survives activity recreation. */
object Virtola {
    @Volatile private var installer: MachineInstaller? = null
    @Volatile private var runner: MachineRunner? = null
    @Volatile private var monitor: MachineMonitor? = null

    fun installer(context: Context): MachineInstaller = installer ?: synchronized(this) {
        installer ?: MachineInstaller(context.applicationContext, runtime(context))
            .also { installer = it }
    }

    fun runner(context: Context): MachineRunner = runner ?: synchronized(this) {
        runner ?: MachineRunner(context.applicationContext, runtime(context))
            .also { runner = it }
    }

    fun monitor(context: Context): MachineMonitor = monitor ?: synchronized(this) {
        monitor ?: MachineMonitor(runner(context), runtime(context))
            .also { monitor = it }
    }

    private fun runtime(context: Context) = ContainerRuntime(context.applicationContext)
}

/**
 * Broadcasts runtime events (install progress, machine status) as maps that
 * go to Flutter unchanged. Listeners are called on the main thread.
 */
object EventBus {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Map<String, Any?>) -> Unit>()

    fun listen(listener: (Map<String, Any?>) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun emit(event: Map<String, Any?>) {
        main.post { listeners.forEach { it(event) } }
    }
}
