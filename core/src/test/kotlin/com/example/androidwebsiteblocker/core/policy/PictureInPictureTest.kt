package com.example.androidwebsiteblocker.core.policy

import com.example.androidwebsiteblocker.core.model.BlockMode
import com.example.androidwebsiteblocker.core.model.BlockSet
import com.example.androidwebsiteblocker.core.model.Foreground
import com.example.androidwebsiteblocker.core.model.LimitScope
import com.example.androidwebsiteblocker.core.model.SoftLimits
import com.example.androidwebsiteblocker.core.model.Target
import com.example.androidwebsiteblocker.core.schedule.DayWindow
import com.example.androidwebsiteblocker.core.schedule.MINUTES_PER_DAY
import com.example.androidwebsiteblocker.core.schedule.WeeklySchedule
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureInPictureTest {
    private var now = Instant.parse("2026-11-16T10:00:00Z")
    private val allWeek = WeeklySchedule(DayOfWeek.entries.map { DayWindow(it, 0, MINUTES_PER_DAY) })
    private val youtube = Foreground("com.google.android.youtube")
    private val insta = Foreground("com.instagram.android")
    private val home = Foreground("com.sec.android.app.launcher")
    private fun min(n: Long) = Duration.ofMinutes(n)

    private fun soft(limits: SoftLimits, scope: LimitScope = LimitScope.EACH_TARGET, vararg apps: Foreground = arrayOf(youtube)) = BlockSet(
        "s", "Videos", BlockMode.SOFT, apps.map { Target.App(it.packageName) }.toSet(), allWeek, limits, limitScope = scope,
    )

    private fun BlockEngine.used(target: Target = Target.App(youtube.packageName)) = usage.entries.single { it.key.target == target }.value

    @Test fun `shrinking into PiP continues the open and keeps counting`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(maxOpens = 3, totalLimit = min(30)))))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        now = now.plus(min(5))
        e.onForegroundChanged(home, now, newPip = youtube) // Home pressed, video keeps playing
        now = now.plus(min(10)) // well past the 15 s grace period
        e.tick(now)
        assertEquals(min(15), e.used().timeUsed)
        assertEquals(1, e.used().opensUsed)
        // Tapping the PiP back to full screen is still the same open.
        assertTrue(e.onForegroundChanged(youtube, now) is Decision.InSession)
        assertEquals(1, e.used().opensUsed)
    }

    @Test fun `PiP runs out of time and stops counting`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(totalLimit = min(10)))))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(home, now, newPip = youtube)
        now = now.plus(min(10))
        e.tick(now)
        assertTrue(e.evaluate(e.pip, now) is Decision.Blocked)
        assertEquals(Decision.Allow, e.evaluate(e.foreground, now)) // the home screen itself is fine
        now = now.plus(min(5))
        e.tick(now)
        assertEquals(min(10), e.used().timeUsed)
    }

    @Test fun `per-open limit ends the open in PiP too`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(perOpenLimit = min(5)))))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(home, now, newPip = youtube)
        assertEquals(now.plus(min(5)), e.nextEvaluationAt(now))
        now = now.plus(min(5))
        e.tick(now)
        assertTrue(e.evaluate(e.pip, now) is Decision.SoftGate)
    }

    @Test fun `closing the PiP is leaving the app`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(maxOpens = 3))))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(home, now, newPip = youtube)
        now = now.plus(min(2))
        e.onForegroundChanged(home, now, newPip = null)
        now = now.plus(min(1)) // past grace
        assertTrue(e.onForegroundChanged(youtube, now) is Decision.SoftGate)
        assertEquals(min(2), e.used().timeUsed)
    }

    @Test fun `shared limits count PiP and foreground time once`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(totalLimit = min(30)), LimitScope.WHOLE_SET, youtube, insta)))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(insta, now, newPip = youtube) // scrolling Instagram with the video on top
        now = now.plus(min(10))
        e.tick(now)
        assertEquals(min(10), e.used(Target.WholeSet).timeUsed)
    }

    @Test fun `separate limits count PiP and foreground apps each`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(totalLimit = min(30)), LimitScope.EACH_TARGET, youtube, insta)))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(insta, now, newPip = youtube)
        e.unlock(now)
        now = now.plus(min(10))
        e.tick(now)
        assertEquals(min(10), e.used(Target.App(youtube.packageName)).timeUsed)
        assertEquals(min(10), e.used(Target.App(insta.packageName)).timeUsed)
    }

    @Test fun `reminder sets count PiP time and remind about it`() {
        val set = BlockSet("r", "Videos", BlockMode.REMINDER, setOf(Target.App(youtube.packageName)), allWeek, SoftLimits(reminderInterval = min(15)))
        val e = BlockEngine(ZoneOffset.UTC, listOf(set))
        e.onForegroundChanged(home, now, newPip = youtube)
        assertEquals(now.plus(min(15)), e.nextEvaluationAt(now))
        now = now.plus(min(15))
        e.tick(now)
        val r = e.collectReminders(now).single()
        assertEquals(min(15), r.used)
        assertEquals(youtube, r.foreground)
    }

    @Test fun `time warnings fire for a PiP video`() {
        val e = BlockEngine(ZoneOffset.UTC, listOf(soft(SoftLimits(totalLimit = min(20)))))
        e.onForegroundChanged(youtube, now)
        e.unlock(now)
        e.onForegroundChanged(home, now, newPip = youtube)
        now = now.plus(min(10))
        e.tick(now)
        val w = e.collectTimeWarnings(now).single()
        assertEquals(min(10), w.threshold)
        assertEquals(youtube, w.foreground)
    }
}
