package app.mfilm.android

import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * The last timings of the slow things, in memory only, for Settings > TIMINGS to copy: a phone's
 * own numbers, without a cable. Holds sizes and counts, never file names or places.
 */
object Perf {
    private const val KEEP = 400
    private val lines = ArrayDeque<String>()

    fun now(): Long = SystemClock.elapsedRealtime()

    fun record(what: String, since: Long) {
        val line = "$what: ${now() - since} ms"
        Log.i(Card.TAG, "time $line")
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > KEEP) lines.removeFirst()
        }
    }

    fun report(): String = synchronized(lines) {
        "M-Film ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
            "${Runtime.getRuntime().availableProcessors()} cores\n" + lines.joinToString("\n")
    }
}
