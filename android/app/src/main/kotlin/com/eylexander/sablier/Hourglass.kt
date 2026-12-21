package com.eylexander.sablier

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.text.format.DateUtils
import org.json.JSONArray

/**
 * A rule: its apps may be on screen [budget] ms in any [window] ms (a sliding window, like sand coming back). With
 * [extra], the pause screen can give [Rules.EXTRA] more, after a wait.
 */
data class Rule(
    val id: String, val name: String, val apps: Set<String>, val budget: Long, val window: Long, val on: Boolean,
    val extra: Boolean,
)

/** A stretch of time one of a rule's apps was on screen, in epoch ms. */
data class Session(val start: Long, val end: Long)

/** A usage event: its type (UsageEvents.Event), the activity's package and class, and when. */
data class Move(val type: Int, val pkg: String, val cls: String, val time: Long)

class Status(val used: Long, val left: Long, val open: Boolean, val until: Long, val sessions: List<Session>) {
    val blocked get() = until > 0
}

/** The window arithmetic, without Android (UsageTest covers it). */
object Hourglass {
    /** Time on screen within [from, to]. */
    fun used(sessions: List<Session>, from: Long, to: Long) =
        sessions.sumOf { maxOf(0L, minOf(it.end, to) - maxOf(it.start, from)) }

    /** First moment from [now] when [need] ms of the budget are free again, if the apps stay closed. */
    fun freeAt(sessions: List<Session>, budget: Long, window: Long, need: Long, now: Long): Long {
        fun ok(t: Long) = budget - used(sessions, t - window, t) >= need
        if (ok(now)) return now
        var lo = now
        var hi = now + window // the whole window has slid past every session
        while (hi - lo > 1000) {
            val mid = (lo + hi) / 2
            if (ok(mid)) hi = mid else lo = mid
        }
        return hi
    }

    /**
     * [sessions] without the first [extra] ms on screen after each grant (and within [window] of it): time earned by
     * waiting on the pause screen, given rather than lent, so it doesn't push the next pause back.
     */
    fun excuse(sessions: List<Session>, grants: List<Long>, extra: Long, window: Long) = grants.fold(sessions) { all, g ->
        var left = extra
        all.flatMap { s ->
            val a = maxOf(s.start, g)
            val cut = minOf(left, maxOf(0, minOf(s.end, g + window) - a))
            left -= cut
            if (cut == 0L) listOf(s)
            else listOfNotNull(Session(s.start, a).takeIf { a > s.start }, Session(a + cut, s.end).takeIf { s.end > a + cut })
        }
    }

    /**
     * Turns usage events (in time order) into sessions of [apps] within [from, now]. Follows each activity like
     * Android's own screen time does: another app coming to the front only suspends the session, since a home swipe
     * let go halfway resumes the launcher, then pauses it, without a word about the app still on screen.
     */
    fun sessions(events: Sequence<Move>, apps: Set<String>, from: Long, now: Long): List<Session> {
        val out = mutableListOf<Session>()
        var start: Long? = null
        // The apps' activities on screen, and those paused but not stopped yet (one class can be there twice).
        val resumed = mutableMapOf<String, Int>()
        val paused = mutableMapOf<String, Int>()
        var cover: String? = null // another app's activity, resumed last
        var dark = false
        var known = false // whether an app already on screen at [from] would have shown up by now
        fun MutableMap<String, Int>.take(a: String): Boolean {
            val n = this[a] ?: return false
            if (n > 1) this[a] = n - 1 else remove(a)
            return true
        }
        fun close(t: Long) {
            start?.let { out += Session(it, t) }
            start = null
            known = true
        }
        fun reopen(t: Long) {
            if (start == null && !dark && cover == null && resumed.isNotEmpty()) start = t
        }
        for (e in events) {
            val activity = "${e.pkg}/${e.cls}"
            val ours = e.pkg in apps
            when (e.type) {
                UsageEvents.Event.ACTIVITY_RESUMED -> if (ours) {
                    resumed.merge(activity, 1, Int::plus)
                    cover = null
                    if (start == null) start = e.time
                } else {
                    close(e.time)
                    cover = activity
                }
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> if (ours) {
                    val stop = e.type == UsageEvents.Event.ACTIVITY_STOPPED
                    // The stop that follows a pause says nothing new; without one (it happens), it counts as the pause.
                    if (stop && paused.take(activity)) continue
                    if (!stop) paused.merge(activity, 1, Int::plus)
                    if (!resumed.take(activity)) {
                        if (known || stop) continue // a screen already left: says nothing of the current one
                        start = from // paused without a resume: on screen since before [from]
                        known = true
                    }
                    if (resumed.isEmpty()) close(e.time)
                } else if (activity == cover) {
                    cover = null
                    reopen(e.time)
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    close(e.time)
                    dark = true
                }
                // Off and on again quickly, the activity may stay resumed: no new resume to start from.
                UsageEvents.Event.SCREEN_INTERACTIVE -> {
                    dark = false
                    reopen(e.time)
                }
            }
        }
        close(now)
        return out
    }

    /** Whether [events] hold one, not in [handled], that may have put an app (back) on screen. */
    fun changed(events: Collection<Move>, handled: Set<Move>) = events.any { it !in handled && it.type in MOVES }

    // Another app's pause too: it can uncover the one below without any other event.
    private val MOVES = setOf(
        UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED,
        UsageEvents.Event.SCREEN_INTERACTIVE,
    )
}

/** Rules (written by the Flutter side as JSON) and their live status from Android's usage stats. */
object Rules {
    const val EXTRA = 5 * 60_000L
    const val EXTRAS = 3 // a day, per rule
    private const val DAY = 86_400_000L
    private const val LEAD = 3_600_000L // read before the window, to know what was on screen when it starts

    fun prefs(c: Context) = c.getSharedPreferences("sablier", Context.MODE_PRIVATE)

    fun load(c: Context): List<Rule> {
        val json = JSONArray(prefs(c).getString("rules", null) ?: return emptyList())
        return (0 until json.length()).map { i ->
            val r = json.getJSONObject(i)
            val apps = r.getJSONArray("apps")
            Rule(
                r.getString("id"), r.getString("name"), (0 until apps.length()).map(apps::getString).toSet(),
                r.getLong("budget") * 60_000, r.getLong("window") * 60_000, r.getBoolean("on"), r.optBoolean("extra"),
            )
        }
    }

    fun status(c: Context, rule: Rule, now: Long): Status {
        val from = now - rule.window
        // A grant's time is cut from the usage up to a window after it, so it needs the events from then.
        val grants = grants(c, rule.id).filter { it > from - rule.window }
        val start = minOf(from, grants.minOrNull() ?: from) - LEAD
        val raw = Hourglass.sessions(events(c, start, now), rule.apps, start, now)
        val sessions = Hourglass.excuse(raw, grants, EXTRA, rule.window)
        val used = Hourglass.used(sessions, from, now)
        // What's left of the last grant: grants are only given while paused, so the time cut since it is its own.
        val bonus = grants.lastOrNull()?.takeIf { it > from }
            ?.let { maxOf(0, EXTRA - Hourglass.used(raw, it, now) + Hourglass.used(sessions, it, now)) } ?: 0
        val key = "until.${rule.id}"
        var until = prefs(c).getLong(key, 0)
        if (until <= now) {
            // Once the budget is spent, the pause lasts until a full minute is back (not a few seconds at a time).
            until = if (used >= rule.budget && bonus == 0L) Hourglass.freeAt(sessions, rule.budget, rule.window, minOf(60_000L, rule.budget), now) else 0
            prefs(c).edit().putLong(key, until).apply()
        }
        val open = raw.lastOrNull()?.end == now
        return Status(used, if (until > 0) 0 else maxOf(0, rule.budget - used) + bonus, open, until, sessions.filter { it.end > from })
    }

    /** When the pause screen gave a rule more time (epoch ms, the last two days). */
    fun grants(c: Context, id: String) =
        prefs(c).getString("grants.$id", null)?.split(',')?.map(String::toLong) ?: emptyList()

    fun extrasToday(c: Context, id: String) = grants(c, id).count(DateUtils::isToday)

    /** Ends the pause of a rule that allows it with [EXTRA] more, [EXTRAS] times a day at most (after the wait). */
    fun extend(c: Context, id: String, now: Long): Boolean {
        val rule = load(c).find { it.id == id } ?: return false
        if (!rule.extra || prefs(c).getLong("until.$id", 0) <= now || extrasToday(c, id) >= EXTRAS) return false
        val grants = grants(c, id).filter { it > now - 2 * DAY } + now
        prefs(c).edit().putLong("until.$id", 0).putString("grants.$id", grants.joinToString(",")).apply()
        return true
    }

    /** The rules holding [pkg] that are paused at [now], with the end of their pause (as [status] stored it). */
    fun paused(c: Context, pkg: String, now: Long) = load(c).filter { it.on && pkg in it.apps }
        .map { it to prefs(c).getLong("until.${it.id}", 0) }
        .filter { it.second > now }

    fun events(c: Context, from: Long, now: Long) = sequence {
        val events = c.getSystemService(UsageStatsManager::class.java).queryEvents(from, now)
        val e = UsageEvents.Event()
        while (events.getNextEvent(e)) yield(Move(e.eventType, e.packageName.orEmpty(), e.className.orEmpty(), e.timeStamp))
    }
}
