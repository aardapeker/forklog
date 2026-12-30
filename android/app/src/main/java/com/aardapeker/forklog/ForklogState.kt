package com.aardapeker.forklog

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** What the screen shows. The service writes it; observers get it on the main thread. */
object ForklogState {
    enum class Status { OFF, CONNECTING, CONNECTED }

    data class Snapshot(val status: Status, val pc: String? = null, val message: String? = null)

    @Volatile
    var current = Snapshot(Status.OFF)
        private set

    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun set(s: Snapshot) {
        current = s
        main.post { listeners.forEach { it(s) } }
    }

    /** Returns the function that stops observing. */
    fun observe(l: (Snapshot) -> Unit): () -> Unit {
        listeners += l
        main.post { l(current) }
        return { listeners -= l }
    }
}
