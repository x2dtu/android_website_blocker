package com.example.androidwebsiteblocker.blocking

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Browser
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.os.Looper
import android.util.Log
import androidx.core.net.toUri
import com.example.androidwebsiteblocker.Browsers
import com.example.androidwebsiteblocker.TAG
import com.example.androidwebsiteblocker.core.model.BlockSet
import com.example.androidwebsiteblocker.core.model.Foreground
import com.example.androidwebsiteblocker.core.model.SoftLimits
import com.example.androidwebsiteblocker.core.model.Target
import com.example.androidwebsiteblocker.core.policy.BlockEngine
import com.example.androidwebsiteblocker.core.policy.Decision
import com.example.androidwebsiteblocker.core.storage.StateActions
import com.example.androidwebsiteblocker.core.storage.setById
import com.example.androidwebsiteblocker.core.storage.streakOf
import com.example.androidwebsiteblocker.data.StateStore
import com.example.androidwebsiteblocker.core.policy.formatDuration
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Runs inside the accessibility service: feeds foreground changes into the [BlockEngine], shows
 * or hides the block screen, persists usage, and schedules re-checks (limits running out, window
 * boundaries, suspensions ending, pending changes applying).
 */
class BlockController(private val service: AccessibilityService, private val store: StateStore) {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tickRunnable = Runnable { tick() }
    private val overlay = BlockPresenter(service, onLeave = ::leave, onContinue = ::unlock)
    private val banner = TimeWarningBanner(service)

    private var zone: ZoneId = ZoneId.systemDefault()
    private var pipBlocked = false
    private var lastPipExpandAt = -PIP_EXPAND_EVERY_MS
    private var engine = BlockEngine(zone, store.state.value.sets, store.state.value.usage)

    fun start() {
        // Block set edits from the UI take effect immediately.
        scope.launch {
            store.state.map { it.sets }.distinctUntilChanged().collect {
                if (it != engine.sets) handle(engine.updateSets(it, now()))
            }
        }
        // Saved block sets that couldn't be read at first were loaded after all: start over with
        // them (including their usage, which the engine would otherwise overwrite).
        scope.launch {
            store.reloads.drop(1).collect {
                val foreground = engine.foreground
                engine = BlockEngine(zone, store.state.value.sets, store.state.value.usage)
                engine.onForegroundChanged(foreground, now())
                tick()
            }
        }
        tick()
    }

    fun stop() {
        scope.cancel()
        handler.removeCallbacks(tickRunnable)
        overlay.hide()
        banner.remove()
    }

    fun onConfigurationChanged() = overlay.relayout()

    fun onForegroundChanged(foreground: Foreground?, pip: Foreground? = null) {
        handle(engine.onForegroundChanged(foreground, now(), pip))
    }

    /** Time zone change: windows are local time, so rebuild with the new zone. */
    fun onTimeChanged() {
        val foreground = engine.foreground
        val pip = engine.pip
        zone = ZoneId.systemDefault()
        engine = BlockEngine(zone, store.state.value.sets, engine.usage)
        engine.onForegroundChanged(foreground, now(), pip)
        tick()
    }

    private fun tick() {
        val now = now()
        store.update { StateActions.maintain(it, now, zone) }
        val sets = store.state.value.sets
        if (sets != engine.sets) engine.updateSets(sets, now)
        handle(engine.tick(now))
    }

    private fun unlock() = handle(engine.unlock(now()))

    /**
     * The block screen's exit (button or Back). For a blocked website, opens a fresh tab in the
     * same browser instead of going home — otherwise reopening the browser lands straight back
     * on the blocked tab. The blocked tab and its history are left alone.
     */
    private fun leave() {
        val fg = engine.foreground
        if (fg != null && isWebsiteBlock(fg) && openSafeTab(fg.packageName)) return
        goHome()
    }

    private fun goHome() {
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    /**
     * True when a website is part of what's blocked (hard or soft) and a new tab would actually
     * get you out — i.e. the browser itself isn't hard-blocked or out of opens. If the browser is
     * only soft-blocked, the new tab may show the browser's own soft block screen, which is fine.
     */
    private fun isWebsiteBlock(fg: Foreground): Boolean {
        if (!Browsers.isBrowser(fg.packageName) || fg.host == null) return false
        val targets = when (val d = engine.evaluate(fg, now())) {
            is Decision.Blocked -> d.blockers.map { concrete(it.setId, it.target, fg) }
            is Decision.SoftGate -> d.gates.map { concrete(it.setId, it.target, fg) }
            else -> return false
        }
        return targets.any { it is Target.Website || it == Target.AdultWebsites } && engine.evaluate(Foreground(fg.packageName), now()) !is Decision.Blocked
    }

    private fun openSafeTab(browserPackage: String): Boolean {
        val host = SAFE_TAB_URL.toUri().host
        if (engine.evaluate(Foreground(browserPackage, host), now()) is Decision.Blocked) return false
        val intent = Intent(Intent.ACTION_VIEW, SAFE_TAB_URL.toUri()).apply {
            setPackage(browserPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // Chromium browsers reuse one tab per application id, so repeated exits don't pile up tabs.
            putExtra(Browser.EXTRA_APPLICATION_ID, service.packageName)
        }
        return try {
            service.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Couldn't open a new tab in $browserPackage", e)
            false
        }
    }

    private fun handle(decision: Decision) {
        val now = now()
        // Collect both so each is marked as sent; a time warning beats a reminder. Either may be
        // about the foreground app or a picture-in-picture video.
        val warning = engine.collectTimeWarnings(now).minByOrNull { it.threshold }
        val reminder = engine.collectReminders(now).maxByOrNull { it.used }
        fun colorOf(setId: String) = store.state.value.setById(setId)?.colorArgb ?: 0xFF9AAAFF
        when {
            warning != null -> {
                val fg = warning.foreground
                val minutes = warning.threshold.toMinutes()
                val left = if (minutes == 1L) "1 minute left" else "$minutes minutes left"
                banner.show(concrete(warning.setId, warning.target, fg), "${label(warning.target, fg)} · $left", warning.setName, colorOf(warning.setId))
            }
            reminder != null -> {
                val fg = reminder.foreground
                val name = if (reminder.target == Target.WholeSet) reminder.setName else label(reminder.target, fg)
                banner.show(concrete(reminder.setId, reminder.target, fg), "$name · ${soFar(reminder.used)} so far", reminder.setName, colorOf(reminder.setId))
            }
        }
        store.update { if (it.usage == engine.usage) it else it.copy(usage = engine.usage) }
        when (decision) {
            Decision.Allow, is Decision.InSession -> overlay.hide()
            is Decision.Blocked, is Decision.SoftGate -> {
                val model = toModel(decision)
                if (model == null) overlay.hide() else overlay.show(model)
            }
        }
        enforcePip(now)
        scheduleNext(now)
    }

    /**
     * A picture-in-picture video whose app is blocked (or needs a new open): the block screen
     * can't cover just that little window, so bring the app back to full screen, where the normal
     * block screen takes over. If it's still floating after that, pause it — again each recheck,
     * so pressing play doesn't help.
     */
    private fun enforcePip(now: Instant) {
        val pip = engine.pip
        val d = pip?.let { engine.evaluate(it, now) }
        pipBlocked = d is Decision.Blocked || d is Decision.SoftGate
        if (!pipBlocked || pip == null) return
        val t = SystemClock.elapsedRealtime()
        if (t - lastPipExpandAt > PIP_EXPAND_EVERY_MS) {
            lastPipExpandAt = t
            Log.i(TAG, "PiP ${pip.packageName} is blocked; bringing it back to full screen")
            expandApp(pip.packageName)
        } else if (t - lastPipExpandAt > PIP_PAUSE_AFTER_MS) {
            Log.i(TAG, "PiP ${pip.packageName} still blocked; pausing playback")
            pauseMedia()
        }
    }

    private fun expandApp(packageName: String) {
        val intent = service.packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
        try {
            service.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Couldn't reopen $packageName", e)
        }
    }

    private fun pauseMedia() {
        val audio = service.getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    private fun scheduleNext(now: Instant) {
        handler.removeCallbacks(tickRunnable)
        val next = listOfNotNull(engine.nextEvaluationAt(now), StateActions.nextPendingAt(store.state.value)).minOrNull()
        // Cap so a missed boundary (e.g. clock change) is caught within a minute.
        // A blocked PiP is rechecked often so it gets paused if it's still floating.
        val maxMs = if (pipBlocked) PIP_RECHECK_MS else MAX_TICK_MS
        val delayMs = (next?.let { Duration.between(now, it).toMillis() + 50 } ?: maxMs).coerceIn(0, maxMs)
        handler.postDelayed(tickRunnable, delayMs)
    }

    private fun toModel(decision: Decision): BlockScreenModel? {
        val state = store.state.value
        val fg = engine.foreground ?: return null
        return when (decision) {
            is Decision.Blocked -> {
                val set = state.setById(decision.primary.setId) ?: return null
                BlockScreenModel(
                    resetKey = "blocked:${fg}",
                    setName = set.name,
                    colorArgb = set.colorArgb,
                    target = concrete(decision.primary.setId, decision.primary.target, fg),
                    targetLabel = label(decision.primary.target, fg),
                    message = set.message,
                    streakDays = state.streakOf(set.id).days,
                    reasons = decision.blockers.map { it.describe() }.distinct(),
                    soft = null,
                    leaveLabel = leaveLabel(fg),
                )
            }
            is Decision.SoftGate -> {
                val gate = decision.primary
                val set = state.setById(gate.setId) ?: return null
                BlockScreenModel(
                    resetKey = "gate:${fg}:${decision.opens?.used}",
                    setName = set.name,
                    colorArgb = set.colorArgb,
                    target = concrete(gate.setId, gate.target, fg),
                    targetLabel = label(gate.target, fg),
                    message = set.message,
                    streakDays = state.streakOf(set.id).days,
                    // With several soft sets (e.g. Chrome + reddit.com), Continue uses an open from each —
                    // list them so that's never a surprise.
                    reasons = if (decision.gates.size > 1) {
                        listOf("Continue uses an open from each:") + decision.gates.map { g ->
                            val left = g.maxOpens?.let { "${it - g.opensUsed} of $it opens left" } ?: "unlimited opens"
                            "• ${g.setName} (${label(g.target, fg)}): $left"
                        }
                    } else {
                        emptyList()
                    },
                    soft = SoftGateInfo(
                        unlockDelay = decision.unlockDelay,
                        opensUsed = decision.opens?.used ?: gate.opensUsed,
                        maxOpens = decision.opens?.max,
                        timeLeft = gate.timeLeft,
                        totalLimit = gate.totalLimit,
                        // Total time is shown as "X of Y left" above, so only the per-open limit here.
                        limitsSummary = set.softLimits.perOpenLimit?.let { "${formatDuration(it)} per open" }.orEmpty(),
                        // With several gating sets, the hardest puzzle setting among them applies.
                        puzzle = decision.gates.mapNotNull { state.setById(it.setId)?.softLimits?.puzzle?.takeIf { p -> p.enabled } }
                            .maxWithOrNull(compareBy({ it.difficulty }, { it.harderEachOpen }, { it.wrongAnswerLockout })),
                    ),
                    leaveLabel = leaveLabel(fg),
                )
            }
            else -> null
        }
    }

    private fun leaveLabel(fg: Foreground) = if (isWebsiteBlock(fg)) "Open a new tab" else "Go to home screen"

    private fun label(target: Target, fg: Foreground): String = when (target) {
        is Target.Website -> fg.host ?: target.domain
        Target.AdultWebsites -> fg.host ?: "Adult website"
        is Target.App -> appLabel(target.packageName)
        // Shared limits: name whatever is actually on screen.
        Target.WholeSet -> fg.host ?: appLabel(fg.packageName)
    }

    /** The concrete target behind [target] for what's on screen (resolves [Target.WholeSet]). */
    private fun concrete(setId: String, target: Target, fg: Foreground): Target {
        if (target != Target.WholeSet) return target
        val set = store.state.value.setById(setId)
        return set?.targets?.firstOrNull { it.matches(fg) } ?: Target.App(fg.packageName)
    }

    /** "15 minutes", "1 hour", "1 h 15 min". */
    private fun soFar(d: Duration): String {
        val h = d.toHours()
        val m = d.toMinutes() % 60
        return when {
            h == 0L -> if (m == 1L) "1 minute" else "$m minutes"
            m == 0L -> if (h == 1L) "1 hour" else "$h hours"
            else -> "$h h $m min"
        }
    }

    private fun appLabel(packageName: String): String = try {
        val pm = service.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        Log.w(TAG, "No label for $packageName", e)
        packageName
    }

    private fun now(): Instant = Instant.now()

    companion object {
        private const val MAX_TICK_MS = 60_000L
        private const val PIP_RECHECK_MS = 2_000L
        private const val PIP_EXPAND_EVERY_MS = 10_000L
        private const val PIP_PAUSE_AFTER_MS = 1_500L
        private const val SAFE_TAB_URL = "https://www.google.com/"

        fun limitsSummary(set: BlockSet): String = limitsSummary(set.softLimits)

        fun limitsSummary(l: SoftLimits): String = listOfNotNull(
            l.perOpenLimit?.let { "${formatDuration(it)} per open" },
            l.totalLimit?.let { "${formatDuration(it)} total" },
        ).joinToString(" · ")
    }
}
