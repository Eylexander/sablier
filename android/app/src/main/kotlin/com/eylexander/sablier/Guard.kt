package com.eylexander.sablier

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast

// Reads the usage events every second while the screen is on (no accessibility service: with one on, apps like
// Instagram run slower). When an app comes, goes or uncovers another, it checks the rules, then again when the time
// left runs out, warns a minute before, and covers the app with the pause screen (MainActivity, allowed from the
// background by the "display over other apps" permission) once the budget is spent, again until it's really covered.
// Whether an app is on screen always comes from the counting (Rules.status), so the two can't disagree.
// Hush runs it: the system keeps a notification listener running, like it did the accessibility service.
class Guard(private val hush: Hush) {
    private val handler = Handler(Looper.getMainLooper())
    private val check = Runnable { check() }
    private val poll = object : Runnable {
        override fun run() {
            poll()
            handler.postDelayed(this, 1000)
        }
    }
    private val power = hush.getSystemService(PowerManager::class.java)
    private var handled = emptySet<Move>() // the usage events of the last poll
    private var polled = 0L
    private var covered = 0L // when the pause screen was last asked for
    private val warned = mutableSetOf<String>()

    fun start() = handler.post(poll)

    fun stop() = handler.removeCallbacksAndMessages(null)

    private fun poll() {
        if (!power.isInteractive) return
        val now = System.currentTimeMillis()
        // A few seconds back: the usage stats record an event a moment after its time. At most an hour on start.
        val from = if (polled == 0L) now - 3_600_000 else polled - 5000
        polled = now
        val events = Rules.events(hush, from, now).toSet()
        val changed = Hourglass.changed(events, handled)
        handled = events
        if (changed) check()
    }

    private fun check() {
        handler.removeCallbacks(check)
        val now = System.currentTimeMillis()
        var next = Long.MAX_VALUE
        for (rule in Rules.load(hush)) {
            if (!rule.on) continue
            val s = Rules.status(hush, rule, now)
            if (!s.open) continue
            if (s.blocked) return pause(rule)
            if (s.left > 60_000) {
                warned.remove(rule.id)
                next = minOf(next, s.left - 60_000)
            } else {
                if (warned.add(rule.id)) Toast.makeText(hush, "${rule.name} : plus qu'une minute", Toast.LENGTH_LONG).show()
                next = minOf(next, s.left)
            }
        }
        // Screen off or app closed in between: the next check sees it, and the app coming back starts another.
        if (next != Long.MAX_VALUE) handler.postDelayed(check, maxOf(next, 1000))
    }

    private fun pause(rule: Rule) {
        // Android may drop or delay it (just after Home is pressed), or the app come back over it at the same moment:
        // look again until the app is covered, but leave it the time to open.
        val wait = covered + COVER - System.currentTimeMillis()
        if (wait in 1..COVER) {
            handler.postDelayed(check, wait)
            return
        }
        covered = System.currentTimeMillis()
        handler.postDelayed(check, COVER)
        hush.hushAll()
        hush.startActivity(
            Intent(hush, MainActivity::class.java)
                .putExtra(MainActivity.PAUSED, rule.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private companion object {
        const val COVER = 2000L
    }
}
