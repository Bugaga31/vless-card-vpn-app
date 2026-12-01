package com.vlesscardvpn.core

/**
 * The first verification after connect or reconnect: a route proven seconds ago needs a shorter
 * ping, not the full budget. A missed fast probe still falls back to the calm full-budget retry,
 * so this only cuts the waiting on routes that are almost certainly alive.
 */
object FastVerifyPolicy {
    // 1.2.277: the fresh-route window widens 2 min -> 5 min: a reconnect or handoff seconds-to-minutes
    // after a good check takes the short first ping instead of the full budget, so the reconnect
    // verdict lands ~3 s sooner. The calm full-budget retry still covers a route that went bad.
    const val RECENT_MS = 5 * 60_000L      // the server passed a full check within the last 5 minutes
    const val FRESH_BUDGET_MS = 3500L      // first probe on a fresh route
    const val FALLBACK_BUDGET_MS = 6500L   // unknown or stale route: the old full budget
    // 1.2.279: the calm second try after a failed first probe is 1000 ms (was 1500 ms), so on a
    // route that just went quiet the reconnect verdict lands ~0.5 s sooner; the fresh-route
    // window and the budgets themselves are untouched.
    const val RETRY_MS = 1000L             // calm second try after a failed first probe

    /** [ageMs] = time since the route's last successful check; null = unknown or a stale result. */
    fun budget(ageMs: Long?): Long = if (ageMs != null && ageMs in 0..RECENT_MS) FRESH_BUDGET_MS else FALLBACK_BUDGET_MS
}
