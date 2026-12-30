package com.naomi.duma

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny shared state + event log between the service, speaker and UI.
 * All listener callbacks are delivered on the main thread.
 */
object DumaLog {

    interface Listener {
        fun onLogChanged()
        fun onStateChanged()
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<Listener>()
    private val entries = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile var status: String = "Idle"
        private set
    @Volatile var heard: String = ""
        private set
    @Volatile var matched: String = ""
        private set

    fun addListener(l: Listener) { synchronized(listeners) { listeners.add(l) } }
    fun removeListener(l: Listener) { synchronized(listeners) { listeners.remove(l) } }

    fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        synchronized(entries) {
            entries.addLast(line)
            while (entries.size > 50) entries.removeFirst()
        }
        notifyListeners { it.onLogChanged() }
    }

    fun setStatus(value: String) {
        status = value
        notifyListeners { it.onStateChanged() }
    }

    fun setHeard(value: String) {
        heard = value
        notifyListeners { it.onStateChanged() }
    }

    fun setMatched(value: String) {
        matched = value
        notifyListeners { it.onStateChanged() }
    }

    fun snapshot(): String = synchronized(entries) { entries.joinToString("\n") }

    private fun notifyListeners(block: (Listener) -> Unit) {
        val copy = synchronized(listeners) { listeners.toList() }
        if (copy.isEmpty()) return
        main.post { copy.forEach(block) }
    }
}
