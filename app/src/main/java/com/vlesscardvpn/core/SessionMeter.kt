package com.vlesscardvpn.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * «Скорость за сессию»: живая история скорости VPN (байт/с), которую сервис считает раз в 5 секунд,
 * пока подключение активно. График на главном экране живёт на этих данных: он уже заполнен, когда
 * экран открывают, даже если тот долго был закрыт. Сбросившиеся системные счётчики (rx меньше прошлого
 * замера, например после перезагрузки) считаются нулевой скоростью, а не всплеском.
 */
object SessionMeter {
    /** 96 замеров × 5 с ≈ 8 минут истории. */
    const val CAP = 96
    const val SAMPLE_MS = 5_000L
    // 1.2.216: while the phone sleeps the meter ticks slower than 5 s — fewer CPU wakeups.
    // 1.2.242: the sleep tick goes 30 s -> 60 s (2 wakeups a minute down to 1); a sleep sample is
    // already past the gap threshold either way, so the wake re-baseline behaviour is unchanged.
    // 1.2.262: the sleep tick goes 60 s -> 300 s — a sleeping sample appends no history point, so
    // the tick exists only to keep the baselines fresh, and any sleep-long gap re-baselines on the
    // first awake sample anyway: 1 CPU wake every 5 minutes buys the same graph as one a minute.
    const val SLEEP_SAMPLE_MS = 300_000L

    /** Скорость в байтах в секунду. */
    data class Sample(val down: Long, val up: Long)
    data class Snapshot(val down: Long, val up: Long, val history: List<Sample>)

    private val _state = MutableStateFlow(Snapshot(0, 0, emptyList()))
    val state: StateFlow<Snapshot> = _state

    @Volatile private var lastRx = -1L
    @Volatile private var lastTx = -1L
    @Volatile private var lastAt = 0L

    /** Новая сессия: история сбрасывается, следующий замер задаёт базовую линию. */
    @Synchronized fun reset() { lastRx = -1; lastTx = -1; lastAt = 0; _state.value = Snapshot(0, 0, emptyList()) }

    /** Абсолютные счётчики процесса (TrafficStats): дельта между замерами = скорость. */
    /** record=false keeps the baselines fresh but appends no history point (the sleeping screen cannot see the graph). */
    @Synchronized fun sample(rx: Long, tx: Long, nowMs: Long, record: Boolean = true): Snapshot {
        val dt = (nowMs - lastAt).coerceAtLeast(1)
        // 1.2.212: a gap far longer than the sampling cadence (doze, process freeze) is not a real
        // speed: its spread-out byte/seconds average would draw a false slow dip on the graph.
        // Treat it as a re-baseline, the same way dropped counters are treated as zero.
        val gap = dt > 3 * SAMPLE_MS
        val down = if (lastRx < 0 || gap || rx < lastRx) 0L else speed(rx - lastRx, dt)
        val up = if (lastTx < 0 || gap || tx < lastTx) 0L else speed(tx - lastTx, dt)
        lastRx = rx; lastTx = tx; lastAt = nowMs
        if (!record) return _state.value
        val s = Snapshot(down, up, (_state.value.history + Sample(down, up)).takeLast(CAP))
        _state.value = s
        return s
    }

    /** Байты за [dtMs] миллисекунд → байты в секунду. */
    private fun speed(bytes: Long, dtMs: Long): Long = bytes * 1000 / dtMs
}
