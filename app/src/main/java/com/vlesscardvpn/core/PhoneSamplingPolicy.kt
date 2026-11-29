package com.vlesscardvpn.core

/** Shared sensor cache only; never used to defer VPN health checks or user probes. */
object PhoneSamplingPolicy {
    const val CACHE_MS = 10_000L
    // 1.2.238: with the screen off nothing on the device changes quickly, so the shared sensor
    // cache (battery %, temperature, thermal) re-samples every 60 s instead of every 10 s; a
    // voice call keeps the fast cache. Awake devices are unchanged.
    const val SLEEP_CACHE_MS = 60_000L
    fun due(now: Long, sampledAt: Long, invalidated: Boolean, cacheMs: Long = CACHE_MS): Boolean =
        invalidated || sampledAt < 0 || now < sampledAt || now - sampledAt >= cacheMs
}
