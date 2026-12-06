package com.example.androidwebsiteblocker.data

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.util.AtomicFile
import com.example.androidwebsiteblocker.TAG
import com.example.androidwebsiteblocker.core.storage.AppState
import com.example.androidwebsiteblocker.core.storage.AppStateCodec
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for persisted state, shared by the UI and the accessibility service
 * (same process). Writes are atomic so a crash mid-write can't corrupt the file.
 *
 * Saving happens on a background thread: on slower phones a write (which waits for the disk)
 * can take long enough to freeze the block screen if done on the main thread. The in-memory
 * state updates immediately; the newest state is always the one written last.
 */
class StateStore(private val file: File, private val retryDelayMs: Long = RETRY_DELAY_MS) {
    private val atomic = AtomicFile(file)
    private val _loadError = MutableStateFlow<String?>(null)

    /**
     * Set when the saved file exists but couldn't be read (after retries). The state is then
     * empty in memory only: [update] does nothing, so the good file on disk is never overwritten
     * with nothing. [reload] tries again.
     */
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val _state = MutableStateFlow(loadOrFlagError() ?: AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _reloads = MutableStateFlow(0)

    /** Increases each time [reload] brings back the saved state, so listeners can start fresh. */
    val reloads: StateFlow<Int> = _reloads.asStateFlow()

    /** Tries reading the saved file again. Returns true if it's loaded (or there was no error). */
    @Synchronized
    fun reload(): Boolean {
        if (_loadError.value == null) return true
        val loaded = loadOrFlagError() ?: return false
        _state.value = loaded
        _reloads.value++
        return true
    }

    /**
     * Applies [transform] and persists if anything changed. Returns the new state. While
     * [loadError] is set, does nothing and returns the current (empty) state.
     */
    @Synchronized
    fun update(transform: (AppState) -> AppState): AppState {
        if (_loadError.value != null) {
            Log.w(TAG, "Ignoring a change: saved block sets couldn't be loaded")
            return _state.value
        }
        val old = _state.value
        val new = transform(old)
        if (new != old) {
            _state.value = new
            pendingWrite.set(new)
            writer.execute(::writeLatest)
        }
        return new
    }

    /** The state waiting to be written; null once a writer has picked it up. */
    private val pendingWrite = AtomicReference<AppState?>(null)

    /** One thread, so writes never overlap or land out of order. */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "state-writer") }

    /** Writes whatever is newest. Several queued updates collapse into one write. */
    private fun writeLatest() {
        val state = pendingWrite.getAndSet(null) ?: return
        try {
            save(state)
        } catch (e: Exception) {
            Log.e(TAG, "Could not save state", e)
        }
    }

    /** Blocks until all queued writes are on disk. For tests. */
    @VisibleForTesting
    fun awaitWrites() {
        writer.submit {}.get()
    }

    /**
     * The saved state, an empty one if nothing was ever saved, or null if the file is there but
     * can't be read — then [loadError] is set. Retries first: right after a restart, reading can
     * fail briefly even though the file is fine.
     */
    private fun loadOrFlagError(): AppState? {
        if (!file.exists()) {
            _loadError.value = null
            return AppState()
        }
        var error: Exception? = null
        repeat(LOAD_TRIES) { attempt ->
            if (attempt > 0 && retryDelayMs > 0) Thread.sleep(retryDelayMs)
            try {
                val loaded = AppStateCodec.decode(atomic.readFully().decodeToString())
                _loadError.value = null
                return loaded
            } catch (e: Exception) {
                error = e
            }
        }
        val e = error!!
        Log.e(TAG, "Could not read state after $LOAD_TRIES tries; not saving anything until it loads", e)
        keepCopyOfUnreadableFile()
        try {
            File(file.parentFile, ERROR_FILE).writeText("${java.util.Date()}\n${e.stackTraceToString()}")
        } catch (w: Exception) {
            Log.w(TAG, "Couldn't write $ERROR_FILE", w)
        }
        _loadError.value = e.toString().lineSequence().first()
        return null
    }

    /** Copies the unreadable file aside for recovery, unless an identical copy is already there. */
    private fun keepCopyOfUnreadableFile() {
        try {
            val bytes = file.readBytes()
            val dir = file.parentFile ?: return
            val existing = dir.listFiles { f -> f.name.startsWith("${file.name}.corrupt-") }.orEmpty()
            if (existing.any { it.length() == bytes.size.toLong() && it.readBytes().contentEquals(bytes) }) return
            File(dir, "${file.name}.corrupt-${System.currentTimeMillis()}").writeBytes(bytes)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't copy the unreadable state file", e)
        }
    }

    private fun save(state: AppState) {
        val out = atomic.startWrite()
        try {
            out.write(AppStateCodec.encode(state).encodeToByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    companion object {
        private const val LOAD_TRIES = 3
        private const val RETRY_DELAY_MS = 200L
        const val ERROR_FILE = "last-load-error.txt"

        @Volatile private var instance: StateStore? = null

        fun get(context: Context): StateStore = instance ?: synchronized(this) {
            instance ?: StateStore(File(context.applicationContext.filesDir, "state.json")).also { instance = it }
        }
    }
}
