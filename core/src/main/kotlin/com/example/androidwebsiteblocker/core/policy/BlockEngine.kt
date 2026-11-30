package com.example.androidwebsiteblocker.core.policy

import com.example.androidwebsiteblocker.core.model.BlockMode
import com.example.androidwebsiteblocker.core.model.BlockSet
import com.example.androidwebsiteblocker.core.model.DEFAULT_REMINDER_INTERVAL
import com.example.androidwebsiteblocker.core.model.Foreground
import com.example.androidwebsiteblocker.core.model.LimitScope
import com.example.androidwebsiteblocker.core.model.SoftLimits
import com.example.androidwebsiteblocker.core.model.Target
import com.example.androidwebsiteblocker.core.schedule.WindowOccurrence
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Usage is tracked per (block set, target, window occurrence), so it resets every occurrence. */
data class UsageKey(val setId: String, val target: Target, val occurrenceKey: String)

/** The current soft-block open. [leftAt] is set while the user is away from the target (grace period). */
data class OpenSession(val used: Duration = Duration.ZERO, val leftAt: Instant? = null)

/** One open, for the usage history screen. [used] is on-screen time, so it excludes grace gaps. */
data class OpenRecord(val startedAt: Instant, val used: Duration = Duration.ZERO)

data class SoftUsage(
    val opensUsed: Int = 0,
    val timeUsed: Duration = Duration.ZERO,
    val session: OpenSession? = null,
    /** Every open this window, oldest first. The last one is the current open if [session] is live. */
    val opens: List<OpenRecord> = emptyList(),
    /** Time-warning thresholds (minutes left) already sent this window. */
    val warned: Set<Int> = emptySet(),
    /** How many "N minutes so far" reminders were shown this window. */
    val remindersSent: Int = 0,
)

/** "You've used [target] for [used] so far" for one set. */
data class UsageReminder(val setId: String, val setName: String, val target: Target, val used: Duration, val foreground: Foreground)

/** "[target] has [threshold] of total time left" for one soft block set. */
data class TimeWarning(val setId: String, val setName: String, val target: Target, val threshold: Duration, val foreground: Foreground)

/**
 * Decides whether the foreground app/site is allowed, and does the screen-time accounting.
 *
 * Driven by events from the app layer:
 *  - [onForegroundChanged] whenever the foreground app/site or the picture-in-picture window
 *    changes (null = screen off / nothing trackable). Transient system UI (notification shade,
 *    recents, keyboard) must NOT be reported.
 *  - [tick] when [nextEvaluationAt] is reached, so limits and window boundaries take effect on time.
 *  - [unlock] when the user presses "continue" on a soft block screen. The unlock delay countdown
 *    is enforced by the UI.
 *
 * Rules:
 *  - Most restrictive wins: any hard block (including an exhausted soft block) beats a soft gate,
 *    and a soft gate beats an open session. With several soft sets, all must be unlocked.
 *  - Time is only counted while the target is on screen inside an unlocked open, inside an active,
 *    enabled, non-suspended window. It counts against every soft set that matches the target.
 *  - Leaving and returning within the set's grace time continues the same open.
 *  - A picture-in-picture window (a video shrunk over the home screen or another app) counts as
 *    using its app too: its time counts, and shrinking an app into it continues the same open.
 *    Time counted by both the app and the PiP window (shared limits) is counted once.
 */
/** Minutes-left marks for [TimeWarning]s. */
val WARNING_MINUTES = listOf(10, 1)

class BlockEngine(
    private val zone: ZoneId,
    sets: List<BlockSet> = emptyList(),
    usage: Map<UsageKey, SoftUsage> = emptyMap(),
) {
    var sets: List<BlockSet> = sets
        private set

    private val _usage = usage.toMutableMap()
    val usage: Map<UsageKey, SoftUsage> get() = _usage.toMap()

    var foreground: Foreground? = null
        private set

    /** The app (and site) playing in a picture-in-picture window, if any. */
    var pip: Foreground? = null
        private set

    /** Everything on screen that's being used: the foreground and the PiP window. */
    private fun visible(): List<Foreground> = listOfNotNull(foreground, pip).distinct()

    private var lastAccrualAt: Instant? = null

    fun updateSets(newSets: List<BlockSet>, now: Instant): Decision {
        accrue(now)
        sets = newSets
        prune(now)
        return evaluate(foreground, now)
    }

    fun onForegroundChanged(newForeground: Foreground?, now: Instant, newPip: Foreground? = null): Decision {
        accrue(now)
        val old = visible()
        foreground = newForeground
        pip = newPip
        val new = visible()
        for ((key, u) in _usage.entries.toList()) {
            val session = u.session ?: continue
            val set = setById(key.setId) ?: continue
            val wasOn = old.any { keyMatches(set, key, it) }
            val isOn = new.any { keyMatches(set, key, it) }
            val limits = set.softLimits
            when {
                wasOn && !isOn -> _usage[key] = u.copy(session = session.copy(leftAt = now))
                isOn && session.leftAt != null -> _usage[key] = u.copy(
                    session = if (liveSession(u, limits, now) != null) session.copy(leftAt = null) else null,
                )
            }
        }
        return evaluate(foreground, now)
    }

    fun tick(now: Instant): Decision {
        accrue(now)
        prune(now)
        return evaluate(foreground, now)
    }

    /** User pressed continue on the soft block screen. Starts a new open for every gate. */
    fun unlock(now: Instant): Decision {
        accrue(now)
        val fg = foreground ?: return Decision.Allow
        val decision = evaluate(fg, now)
        if (decision !is Decision.SoftGate) return decision
        for (pair in activePairs(fg, now)) {
            if (pair.set.mode != BlockMode.SOFT) continue
            val key = pair.key
            val u = _usage[key] ?: SoftUsage()
            if (liveSession(u, pair.set.softLimits, now) != null) continue
            _usage[key] = u.copy(opensUsed = u.opensUsed + 1, session = OpenSession(), opens = u.opens + OpenRecord(now))
        }
        return evaluate(fg, now)
    }

    /** Read-only decision for [fg] at [now]. */
    fun evaluate(fg: Foreground?, now: Instant): Decision {
        if (fg == null) return Decision.Allow
        val blockers = mutableListOf<Blocker>()
        val gates = mutableListOf<Pair<Gate, Duration>>()
        val sessions = mutableListOf<Duration?>()

        for (pair in activePairs(fg, now)) {
            val set = pair.set
            val until = pair.occurrence.end
            if (set.mode == BlockMode.REMINDER) continue // never blocks
            if (set.mode == BlockMode.HARD) {
                blockers += Blocker(set.id, set.name, pair.target, BlockReason.Scheduled, until)
                continue
            }
            val limits = set.softLimits
            val u = _usage[pair.key] ?: SoftUsage()
            val session = liveSession(u, limits, now)
            when {
                limits.totalLimit != null && u.timeUsed >= limits.totalLimit ->
                    blockers += Blocker(set.id, set.name, pair.target, BlockReason.TotalTimeExceeded(limits.totalLimit), until)
                session != null -> sessions += listOfNotNull(
                    limits.perOpenLimit?.minus(session.used),
                    limits.totalLimit?.minus(u.timeUsed),
                ).minOrNull()
                limits.maxOpens != null && u.opensUsed >= limits.maxOpens ->
                    blockers += Blocker(set.id, set.name, pair.target, BlockReason.OpensExhausted(limits.maxOpens), until)
                else -> gates += Gate(set.id, set.name, pair.target, u.opensUsed, limits.maxOpens, u.timeUsed, limits.totalLimit) to limits.unlockDelay
            }
        }

        if (blockers.isNotEmpty()) {
            return Decision.Blocked(blockers.sortedByDescending { it.until })
        }
        if (gates.isNotEmpty()) {
            val sorted = gates.map { it.first }
                .sortedBy { g -> g.maxOpens?.let { it - g.opensUsed } ?: Int.MAX_VALUE }
            val opens = sorted.first().let { g -> g.maxOpens?.let { OpenCount(g.opensUsed, it) } }
            return Decision.SoftGate(sorted, gates.maxOf { it.second }, opens)
        }
        if (sessions.isNotEmpty()) {
            return Decision.InSession(sessions.filterNotNull().minOrNull())
        }
        return Decision.Allow
    }

    /** When the app should call [tick] next, or null if nothing will change on its own. */
    fun nextEvaluationAt(now: Instant): Instant? {
        val candidates = mutableListOf<Instant>()
        for (set in sets) {
            if (!set.enabled) continue
            set.schedule.nextChange(now, zone)?.let { candidates += it }
            set.suspendedUntil?.takeIf { it.isAfter(now) }?.let { candidates += it }
        }
        for (v in visible()) (evaluate(v, now) as? Decision.InSession)?.remaining?.let { candidates += now.plus(it) }
        upcomingWarnings(now).forEach { candidates += it }
        upcomingReminders(now).forEach { candidates += it }
        return candidates.minOrNull()
    }

    /**
     * Time warnings that are due now for what's on screen; each is returned once per window.
     * Call after [tick] / [onForegroundChanged]. If several are due at once, only the most
     * urgent is returned (the others are marked as sent).
     */
    fun collectTimeWarnings(now: Instant): List<TimeWarning> {
        val due = mutableListOf<TimeWarning>()
        for ((fg, pair) in warnable(now)) {
            val u = _usage.getValue(pair.key)
            val total = pair.set.softLimits.totalLimit!!
            val left = total - u.timeUsed
            val thresholds = WARNING_MINUTES.filter { m -> m !in u.warned && Duration.ofMinutes(m.toLong()) < total && left <= Duration.ofMinutes(m.toLong()) }
            if (thresholds.isEmpty() || left <= Duration.ZERO) continue
            _usage[pair.key] = u.copy(warned = u.warned + thresholds)
            val mostUrgent = thresholds.min()
            due += TimeWarning(pair.set.id, pair.set.name, pair.target, Duration.ofMinutes(mostUrgent.toLong()), fg)
        }
        return due
    }

    /**
     * "N minutes so far" reminders due now for what's on screen, at most one per set per call.
     * Each multiple of the interval is reminded once per window.
     */
    fun collectReminders(now: Instant): List<UsageReminder> {
        val due = mutableListOf<UsageReminder>()
        for ((fg, pair, interval) in remindable(now)) {
            val u = _usage[pair.key] ?: SoftUsage()
            val reached = (u.timeUsed.toMillis() / interval.toMillis()).toInt()
            if (reached <= u.remindersSent) continue
            _usage[pair.key] = u.copy(remindersSent = reached)
            due += UsageReminder(pair.set.id, pair.set.name, pair.target, interval.multipliedBy(reached.toLong()), fg)
        }
        return due
    }

    private fun upcomingReminders(now: Instant): List<Instant> {
        return remindable(now).map { (_, pair, interval) ->
            val u = _usage[pair.key] ?: SoftUsage()
            now.plus(interval.multipliedBy((u.remindersSent + 1).toLong()) - u.timeUsed)
        }.filter { it.isAfter(now) }
    }

    /** [remindablePairs] for everything visible, each usage key once, with what it's on. */
    private fun remindable(now: Instant): List<Triple<Foreground, ActivePair, Duration>> {
        val seen = mutableSetOf<UsageKey>()
        return visible().flatMap { fg ->
            remindablePairs(fg, now).filter { seen.add(it.first.key) }.map { (pair, interval) -> Triple(fg, pair, interval) }
        }
    }

    /** [warnablePairs] for everything visible that's in an open, each usage key once. */
    private fun warnable(now: Instant): List<Pair<Foreground, ActivePair>> {
        val seen = mutableSetOf<UsageKey>()
        return visible().filter { evaluate(it, now) is Decision.InSession }.flatMap { fg ->
            warnablePairs(fg, now).filter { seen.add(it.key) }.map { fg to it }
        }
    }

    /** Pairs on screen that are being counted right now and have reminders, with their interval. */
    private fun remindablePairs(fg: Foreground, now: Instant): List<Pair<ActivePair, Duration>> {
        val decision = evaluate(fg, now)
        if (decision is Decision.Blocked || decision is Decision.SoftGate) return emptyList()
        return activePairs(fg, now).mapNotNull { pair ->
            val l = pair.set.softLimits
            when (pair.set.mode) {
                BlockMode.REMINDER -> pair to (l.reminderInterval ?: DEFAULT_REMINDER_INTERVAL)
                BlockMode.SOFT -> {
                    val u = _usage[pair.key]
                    if (l.reminderInterval != null && u != null && liveSession(u, l, now) != null) pair to l.reminderInterval else null
                }
                BlockMode.HARD -> null
            }
        }
    }

    /** When each pending warning for what's on screen will be due, assuming it stays on screen. */
    private fun upcomingWarnings(now: Instant): List<Instant> {
        return warnable(now).flatMap { (_, pair) ->
            val u = _usage.getValue(pair.key)
            val total = pair.set.softLimits.totalLimit!!
            val left = total - u.timeUsed
            WARNING_MINUTES.map { Duration.ofMinutes(it.toLong()) to it }
                .filter { (d, m) -> m !in u.warned && d < total && left > d }
                .map { (d, _) -> now.plus(left - d) }
        }
    }

    /** Soft pairs on screen with a live open, a total limit, and warnings turned on. */
    private fun warnablePairs(fg: Foreground, now: Instant): List<ActivePair> = activePairs(fg, now).filter { pair ->
        val l = pair.set.softLimits
        val u = _usage[pair.key]
        pair.set.mode == BlockMode.SOFT && l.timeWarnings && l.totalLimit != null && u != null && liveSession(u, l, now) != null
    }

    private data class ActivePair(val set: BlockSet, val target: Target, val occurrence: WindowOccurrence) {
        val key get() = UsageKey(set.id, target, occurrence.key)
    }

    private fun activePairs(fg: Foreground, now: Instant): List<ActivePair> = buildList {
        for (set in sets) {
            if (!set.enabled || set.isSuspended(now)) continue
            val occurrence = set.schedule.occurrenceAt(now, zone) ?: continue
            if (set.limitScope == LimitScope.WHOLE_SET) {
                // One shared count for the whole set, whichever of its apps/sites is on screen.
                if (set.matches(fg)) add(ActivePair(set, Target.WholeSet, occurrence))
            } else {
                for (target in set.targets) {
                    if (target.matches(fg)) add(ActivePair(set, target, occurrence))
                }
            }
        }
    }

    /** The open still counts if the user hasn't been away longer than the grace time and it has time left. */
    private fun liveSession(u: SoftUsage, limits: SoftLimits, now: Instant): OpenSession? {
        val s = u.session ?: return null
        if (s.leftAt != null && Duration.between(s.leftAt, now) > limits.graceTime) return null
        if (limits.perOpenLimit != null && s.used >= limits.perOpenLimit) return null
        return s
    }

    /** Adds on-screen time since the last event to every open session in use (foreground and PiP). */
    private fun accrue(now: Instant) {
        val from = lastAccrualAt
        lastAccrualAt = now
        if (from == null || !now.isAfter(from)) return
        val elapsed = Duration.between(from, now)
        val counted = mutableSetOf<UsageKey>()
        for (fg in visible()) {
            // Only time actually spent in the app counts — not time on a block screen.
            val decision = evaluate(fg, from)
            if (decision is Decision.Blocked || decision is Decision.SoftGate) continue
            for (pair in activePairs(fg, from)) if (counted.add(pair.key)) accruePair(pair, from, elapsed)
        }
    }

    private fun accruePair(pair: ActivePair, from: Instant, elapsed: Duration) {
        if (pair.set.mode == BlockMode.REMINDER) {
            val u = _usage[pair.key] ?: SoftUsage()
            _usage[pair.key] = u.copy(timeUsed = u.timeUsed + elapsed)
            return
        }
        if (pair.set.mode != BlockMode.SOFT) return
        val u = _usage[pair.key] ?: return
        val session = liveSession(u, pair.set.softLimits, from) ?: return
        _usage[pair.key] = u.copy(
            timeUsed = u.timeUsed + elapsed,
            session = session.copy(used = session.used + elapsed),
            opens = u.opens.dropLast(1) + (u.opens.lastOrNull()?.let { it.copy(used = it.used + elapsed) } ?: OpenRecord(from, elapsed)),
        )
    }

    /** Drops usage from past occurrences and deleted sets. */
    private fun prune(now: Instant) {
        val current = sets.associate { it.id to it.schedule.occurrenceAt(now, zone)?.key }
        _usage.keys.removeAll { key -> current[key.setId] != key.occurrenceKey }
    }

    private fun setById(id: String) = sets.firstOrNull { it.id == id }

    /** Whether a usage key covers [fg] — for shared limits, any of the set's targets. */
    private fun keyMatches(set: BlockSet, key: UsageKey, fg: Foreground): Boolean =
        if (key.target == Target.WholeSet) set.matches(fg) else key.target.matches(fg)
}
