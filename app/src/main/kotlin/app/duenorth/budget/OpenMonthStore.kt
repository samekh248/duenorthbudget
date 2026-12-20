package app.duenorth.budget

import app.duenorth.budget.core.MonthReviewPage
import app.duenorth.budget.core.MonthShell
import app.duenorth.budget.design.MonthWindow
import java.time.YearMonth

data class MonthSnapshot(
    val month: YearMonth,
    val shell: MonthShell,
    val review: MonthReviewPage?,
)

/**
 * One open month for the home pivot. Cache hits apply shell and review in the same call.
 * Gestures hold row updates until [flushPending].
 */
class OpenMonthStore(
    initial: YearMonth = YearMonth.now(),
) {
    var openMonth: YearMonth = initial
        private set
    var pendingMonth: YearMonth? = null
        private set
    var shell: MonthShell? = null
        private set
    var review: MonthReviewPage? = null
        private set

    // Warming fills this from a background thread while the main thread reads and clears it, so every touch locks.
    private val cache = LinkedHashMap<YearMonth, MonthSnapshot>()

    /**
     * Bumped each time the cache is dropped. A read started before a drop can finish after it; [put] with the
     * generation the read began under keeps that stale month out, so a swipe never shows figures from before an edit.
     */
    @Volatile
    var generation = 0
        private set
    var window: MonthWindow = MonthWindow.around(YearMonth.now())
        private set

    fun rebuildWindow(anchor: YearMonth = YearMonth.now()) {
        window = MonthWindow.around(anchor)
    }

    fun reset(month: YearMonth = YearMonth.now()) {
        openMonth = month
        pendingMonth = null
        shell = null
        review = null
        drop()
        rebuildWindow(YearMonth.now())
    }

    /** Forgets every cached month but keeps what is on screen; the next select reloads. */
    fun invalidate() = drop()

    private fun drop() =
        synchronized(cache) {
            generation++
            cache.clear()
        }

    /** Caches [snapshot] unless the cache was dropped since [readGeneration], when its figures may be stale. */
    fun put(
        snapshot: MonthSnapshot,
        readGeneration: Int = generation,
    ): Boolean =
        synchronized(cache) {
            if (readGeneration != generation) return false
            cache[snapshot.month] = snapshot
            true
        }

    fun cached(month: YearMonth): MonthSnapshot? = synchronized(cache) { cache[month] }

    /** Returns true when shell and review were applied from cache. */
    fun select(
        month: YearMonth,
        gestureActive: Boolean,
    ): Boolean {
        if (!window.contains(month)) return false
        openMonth = month
        if (gestureActive) {
            pendingMonth = month
            return false
        }
        pendingMonth = null
        val hit = cached(month) ?: return false
        shell = hit.shell
        review = hit.review
        return true
    }

    fun flushPending(gestureActive: Boolean): Boolean {
        if (gestureActive) return false
        val month = pendingMonth ?: return false
        return select(month, gestureActive = false)
    }

    fun applyLoaded(
        snapshot: MonthSnapshot,
        gestureActive: Boolean,
        readGeneration: Int = generation,
    ) {
        put(snapshot, readGeneration)
        if (snapshot.month != openMonth) return
        if (gestureActive) {
            pendingMonth = snapshot.month
            return
        }
        shell = snapshot.shell
        review = snapshot.review
        pendingMonth = null
    }

    fun editorMonth(pinnedMonth: YearMonth?): YearMonth = pinnedMonth ?: openMonth
}
