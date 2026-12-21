package com.eylexander.sablier

import android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED
import android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
import android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED
import android.app.usage.UsageEvents.Event.SCREEN_INTERACTIVE
import android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// cd android && ./gradlew :app:testDebugUnitTest
class HourglassTest {
    private val min = 60_000L
    private val hour = 60 * min
    private val insta = setOf("com.instagram.android")

    private fun on(cls: String, t: Long) = Move(ACTIVITY_RESUMED, "com.instagram.android", cls, t)
    private fun off(cls: String, t: Long) = Move(ACTIVITY_PAUSED, "com.instagram.android", cls, t)
    private fun other(t: Long) = Move(ACTIVITY_RESUMED, "com.android.launcher", "Launcher", t)
    private fun otherOff(t: Long) = Move(ACTIVITY_PAUSED, "com.android.launcher", "Launcher", t)
    private fun stop(cls: String, t: Long) = Move(ACTIVITY_STOPPED, "com.instagram.android", cls, t)
    private fun screenOff(t: Long) = Move(SCREEN_NON_INTERACTIVE, "android", "", t)
    private fun screenOn(t: Long) = Move(SCREEN_INTERACTIVE, "android", "", t)
    private fun sessions(vararg events: Move, now: Long = 20 * min) = Hourglass.sessions(events.asSequence(), insta, 0, now)

    @Test
    fun usedClipsToTheWindow() {
        val s = listOf(Session(0, 10 * min), Session(50 * min, 55 * min))
        assertEquals(15 * min, Hourglass.used(s, 0, hour))
        assertEquals(7 * min, Hourglass.used(s, 5 * min, 52 * min)) // 5 of the first, 2 of the second
    }

    @Test
    fun budgetComesBackAWindowLater() {
        // 5 min used from 10:00 to 10:05 (in minutes since 9:30): with 5 min/h, a full minute is free at 11:01.
        val s = listOf(Session(30 * min, 35 * min))
        val now = 36 * min
        val at = Hourglass.freeAt(s, 5 * min, hour, min, now)
        assertEquals((91 * min).toDouble(), at.toDouble(), 1000.0)
        assertEquals(now, Hourglass.freeAt(s, 10 * min, hour, min, now)) // budget not spent: free now
    }

    @Test
    fun grantedTimeIsNotCounted() {
        // 5 min/h spent from 10:00 to 10:05, a grant at 10:06, then 10:06–10:09 and 10:20–10:25 on screen.
        val s = listOf(Session(0, 5 * min), Session(6 * min, 9 * min), Session(20 * min, 25 * min))
        val e = Hourglass.excuse(s, listOf(6 * min), 5 * min, hour)
        assertEquals(listOf(Session(0, 5 * min), Session(22 * min, 25 * min)), e) // 3 + 2 min given
        // Back at the same time as without the grant's 5 minutes: 11:01 for the first, then the rest.
        assertEquals((61 * min).toDouble(), Hourglass.freeAt(e.take(1), 5 * min, hour, min, 9 * min).toDouble(), 1000.0)
        // Nothing cut more than a window after the grant.
        assertEquals(s, Hourglass.excuse(s, listOf(-2 * hour), 5 * min, hour))
    }

    @Test
    fun sessionsFromEvents() {
        val s = sessions(
            off("Main", 2 * min), // was open when the window started
            other(3 * min),
            on("Main", 10 * min),
            other(12 * min), // switched without a pause event
            on("Main", 20 * min),
            screenOff(21 * min),
            on("Main", 30 * min), // still on screen
            now = 31 * min,
        )
        assertEquals(listOf(Session(0, 2 * min), Session(10 * min, 12 * min), Session(20 * min, 21 * min), Session(30 * min, 31 * min)), s)
    }

    @Test
    fun anActivityPausedAfterTheNextOneResumedKeepsTheSession() {
        val all = listOf(Session(10 * min, 15 * min))
        assertEquals(all, sessions(on("Main", 10 * min), on("Reels", 11 * min), off("Main", 11 * min), off("Reels", 15 * min)))
        // Two screens of the same class.
        assertEquals(all, sessions(on("Modal", 10 * min), on("Modal", 11 * min), off("Modal", 11 * min), off("Modal", 15 * min)))
        // Already open when the window started.
        assertEquals(listOf(Session(0, 15 * min)), sessions(on("Reels", 11 * min), off("Main", 11 * min), off("Reels", 15 * min)))
    }

    @Test
    fun leavingAndComingBackQuicklyStillCounts() {
        // The first screen's pause comes after leaving and opening reels: still there at 20.
        assertEquals(
            listOf(Session(10 * min, 11 * min), Session(12 * min, 20 * min)),
            sessions(on("Main", 10 * min), other(11 * min), on("Reels", 12 * min), off("Main", 12 * min + 5)),
        )
        // Several times in a row.
        assertEquals(
            10 * min,
            Hourglass.used(
                sessions(
                    on("Main", 5 * min), off("Main", 6 * min), other(6 * min), on("Main", 7 * min), off("Main", 8 * min),
                    other(8 * min), on("Main", 12 * min), on("Reels", 13 * min), off("Main", 13 * min),
                ),
                0, 20 * min,
            ),
        )
    }

    @Test
    fun screenOffAndOnStillCounts() {
        val back = listOf(Session(10 * min, 11 * min), Session(12 * min, 20 * min))
        // Off and on before the activity is paused: no new resume.
        assertEquals(back, sessions(on("Reels", 10 * min), screenOff(11 * min), screenOn(12 * min)))
        // Then a switch to another screen of the same class.
        assertEquals(back, sessions(on("Modal", 10 * min), screenOff(11 * min), screenOn(12 * min), on("Modal", 13 * min), off("Modal", 13 * min)))
        // The usual way: paused while off, so the lock screen doesn't count.
        assertEquals(
            listOf(Session(10 * min, 11 * min), Session(15 * min, 20 * min)),
            sessions(on("Reels", 10 * min), screenOff(11 * min), off("Reels", 11 * min), screenOn(12 * min), on("Reels", 15 * min)),
        )
        // Left before the screen went off: nothing more.
        assertEquals(listOf(Session(10 * min, 11 * min)), sessions(on("Reels", 10 * min), other(11 * min), screenOff(12 * min), screenOn(13 * min)))
    }

    @Test
    fun aHomeSwipeLetGoHalfwayStillCounts() {
        // As logged by a Pixel 7 Pro (Android 17): the launcher comes and goes, Instagram never pauses.
        val swipe = arrayOf(on("Main", 5 * min), other(6 * min), otherOff(7 * min))
        assertEquals(listOf(Session(5 * min, 6 * min), Session(7 * min, 20 * min)), sessions(*swipe))
        assertEquals(
            listOf(Session(5 * min, 6 * min), Session(7 * min, 9 * min)),
            sessions(*swipe, other(9 * min), off("Main", 9 * min + 1), stop("Main", 9 * min + 2), otherOff(12 * min)),
        )
        // The screen goes off during the swipe.
        assertEquals(
            listOf(Session(5 * min, 6 * min)),
            sessions(on("Main", 5 * min), other(6 * min), screenOff(6 * min), otherOff(6 * min + 1), off("Main", 6 * min + 2)),
        )
    }

    @Test
    fun aStopWithoutAPauseEndsTheSession() {
        assertEquals(
            listOf(Session(5 * min, 6 * min)),
            sessions(on("Main", 5 * min), other(6 * min), stop("Main", 6 * min + 1), otherOff(8 * min)),
        )
        // The stop of a screen replaced by another of the same class doesn't.
        val s = sessions(on("Main", 5 * min), off("Main", 6 * min), on("Main", 6 * min), stop("Main", 7 * min))
        assertEquals(listOf(Session(5 * min, 6 * min), Session(6 * min, 20 * min)), s)
    }

    @Test
    fun changedSeesEveryReturn() {
        val first = listOf(on("Main", 3000))
        assertTrue(Hourglass.changed(first, emptySet()))
        assertFalse(Hourglass.changed(first, first.toSet())) // polls overlap
        // Out and back between two polls, the same app in front.
        assertTrue(Hourglass.changed(first + other(3500) + on("Main", 3900), first.toSet()))
        // Recorded late, or in the same millisecond as one already handled.
        assertTrue(Hourglass.changed(listOf(on("Main", 2900), other(3000)), setOf(other(3000))))
        assertTrue(Hourglass.changed(listOf(other(3000), on("Main", 3000)), setOf(other(3000))))
        assertTrue(Hourglass.changed(listOf(otherOff(4000)), emptySet())) // a home swipe let go
        assertTrue(Hourglass.changed(listOf(screenOn(4000)), emptySet()))
        assertFalse(Hourglass.changed(listOf(screenOff(5000)), emptySet()))
    }
}
