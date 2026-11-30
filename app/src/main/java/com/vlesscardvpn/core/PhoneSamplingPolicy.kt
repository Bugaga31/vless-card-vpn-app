package com.vlesscardvpn.core

/** Shared sensor cache only; never used to defer VPN health checks or user probes. */
object PhoneSamplingPolicy {
    const val CACHE_MS = 10_000L
    // 1.2.238: with the screen off nothing on the device changes quickly, so the shared sensor
    // cache (battery %, temperature, thermal) re-samples every 60 s instead of every 10 s; a
    // voice call keeps the fast cache. Awake devices are unchanged.
    // 1.2.265: the sleep cache stretches 60 s -> 120 s — a dozing phone's battery level, skin
    // temperature and thermal state drift on a scale of minutes, so a re-sample every minute
    // burned one binder wake a minute for values that had not moved; on wake the fast 10 s
    // cache applies at once, and an explicit invalidation (generation or voice-call change)
    // still re-samples immediately. Awake devices are unchanged.
    const val SLEEP_CACHE_MS = 120_000L
    fun due(now: Long, sampledAt: Long, invalidated: Boolean, cacheMs: Long = CACHE_MS): Boolean =
        invalidated || sampledAt < 0 || now < sampledAt || now - sampledAt >= cacheMs
}
