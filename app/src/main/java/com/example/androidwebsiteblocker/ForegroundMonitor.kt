package com.example.androidwebsiteblocker

import android.util.Log
import com.example.androidwebsiteblocker.core.model.Foreground
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One foreground change. [foreground] null = screen off / locked. [pip]: app in a picture-in-picture window. */
data class ForegroundLogEntry(val atMillis: Long, val foreground: Foreground?, val pip: Foreground? = null)

/**
 * In-process hub between the accessibility service and the UI: the current foreground and a
 * recent history of changes, so tracking can be checked against reality on the debug screen.
 */
object ForegroundMonitor {
    private const val MAX_LOG = 300

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    private val _current = MutableStateFlow<Foreground?>(null)
    val current: StateFlow<Foreground?> = _current.asStateFlow()

    private val _pip = MutableStateFlow<Foreground?>(null)
    /** App playing in a picture-in-picture window. */
    val pip: StateFlow<Foreground?> = _pip.asStateFlow()

    private val _log = MutableStateFlow<List<ForegroundLogEntry>>(emptyList())
    /** Newest first. */
    val log: StateFlow<List<ForegroundLogEntry>> = _log.asStateFlow()

    fun setServiceConnected(connected: Boolean) {
        _serviceConnected.value = connected
    }

    /** Returns true if this was a change. */
    fun report(foreground: Foreground?, pip: Foreground?, nowMillis: Long): Boolean {
        if (foreground == _current.value && pip == _pip.value && _log.value.isNotEmpty()) return false
        _current.value = foreground
        _pip.value = pip
        _log.update { (listOf(ForegroundLogEntry(nowMillis, foreground, pip)) + it).take(MAX_LOG) }
        Log.i(
            TAG,
            "Foreground: ${foreground?.packageName ?: "<screen off/locked>"}${foreground?.host?.let { " ($it)" } ?: ""}" +
                (pip?.let { " + PiP ${it.packageName}${it.host?.let { h -> " ($h)" } ?: ""}" } ?: ""),
        )
        return true
    }
}
