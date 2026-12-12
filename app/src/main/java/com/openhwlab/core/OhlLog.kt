package com.openhwlab.core

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-process ring log, readable by the UI and via the socket (OP_LOGS). */
object OhlLog {
    private const val MAX = 400
    private val buf = ArrayDeque<String>(MAX)
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun i(tag: String, msg: String) {
        // SimpleDateFormat is not thread-safe; socket + UI threads log concurrently.
        val time = synchronized(fmt) { fmt.format(Date()) }
        val line = "$time [$tag] $msg"
        synchronized(lock) {
            buf.addLast(line)
            while (buf.size > MAX) buf.removeFirst()
        }
        Log.i("OHWL/$tag", msg)
    }

    fun snapshot(): List<String> = synchronized(lock) { buf.toList() }

    fun clear() = synchronized(lock) { buf.clear() }
}
