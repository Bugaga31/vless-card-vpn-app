package com.vlesscardvpn.field

import com.vlesscardvpn.core.LinkStabilityPolicy
import kotlinx.coroutines.flow.MutableStateFlow

enum class Link(val label: String) {
    WIFI("Wi-Fi"), CELL("Мобильная сеть"), OTHER("Другая сеть");
    companion object {
        fun from(profile: String) = when {
            profile.startsWith("Wi-Fi") -> WIFI
            profile.startsWith("Моб.") -> CELL
            else -> OTHER
        }
    }
}

data class Reading(val ms: Int, val dns: Boolean, val telegram: Boolean?) {
    val ok get() = ms > 0 && dns && telegram != false
}

data class Trial(val kind: Link, val mask: String, val exitCode: String, val firstMs: Long,
                 val readings: List<Reading>, val switches: Int, val stopped: Boolean = false) {
    val complete get() = readings.size == 5
    val summary get() = LinkStabilityPolicy.summarize(readings.map { LinkStabilityPolicy.Sample(it.ok,it.ms) },4500)
    val status get() = when {
        stopped && !complete -> "Серия прервана"
        !complete -> "Проверка · ${readings.size}/5"
        summary.stable == true -> "Серия пройдена"
        summary.answered < 5 -> "Были сбои"
        else -> "Большой разброс"
    }
    fun text(): String = buildString {
        appendLine("${kind.label} · $status")
        appendLine("RU → $exitCode · $mask · старт $firstMs мс")
        append("HTTPS ${readings.count { it.ms>0 }}/${readings.size} · DNS ${readings.count { it.dns }}/${readings.size}")
        if (readings.any { it.telegram!=null }) append(" · TG ${readings.count { it.telegram==true }}/${readings.size}")
        summary.medianMs?.let { append("\nМедиана HTTPS $it мс · разброс ${summary.spreadMs} мс") }
        append("\nСмен маршрута за сеанс · $switches")
    }
}

data class FieldState(
    val running: Boolean = false, val live: Boolean = false, val line: String = "VPN выключен",
    val active: Link? = null, val backups: Int = 0, val alternate: Boolean = false,
    val reports: Map<Link,Trial> = emptyMap(), val attempt: Int = 0
) {
    fun interrupt() = copy(live=false,backups=0,alternate=false,active=null,
        reports=reports.mapValues { (_,t) -> if (t.complete) t else t.copy(stopped=true) })
    companion object { val flow = MutableStateFlow(FieldState()) }
}
